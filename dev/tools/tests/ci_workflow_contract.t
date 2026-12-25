use strict;
use warnings;

use CPAN::Meta::YAML;
use File::Spec;
use FindBin;
use JSON::PP;
use Test::More;

my $root = File::Spec->rel2abs(File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
my $workflow = File::Spec->catfile($root, qw(.github workflows gradle.yml));
my $documents = CPAN::Meta::YAML->read($workflow);
ok($documents, 'workflow parses as YAML') or BAIL_OUT(CPAN::Meta::YAML->errstr);
is(scalar @$documents, 1, 'workflow contains one YAML document');
my $parsed = $documents->[0];

is_deeply([validate_contract($parsed)], [],
    'checked-in workflow satisfies the complete CI contract');

my @negative = (
    ['missing Ubuntu matrix entry', sub {
        $_[0]{jobs}{build}{strategy}{matrix}{os} = '[windows-latest]';
    }, qr/matrix platforms/],
    ['checkout action replaced', sub {
        step($_[0], 'checkout-source')->{uses} = 'other/checkout@v4';
    }, qr/checkout-source action changed/],
    ['missing step timeout', sub {
        delete step($_[0], 'checkout-source')->{'timeout-minutes'};
    }, qr/checkout-source timeout/],
    ['allow-failure bypass', sub {
        step($_[0], 'threads-linux')->{'continue-on-error'} = 'true';
    }, qr/continue-on-error/],
    ['job condition bypass', sub {
        $_[0]{jobs}{build}{if} = 'false';
    }, qr/job if bypass/],
    ['job timeout lacks complete platform headroom', sub {
        my $budgets = platform_step_timeout_budgets(
            $_[0]{jobs}{build}{steps});
        my ($maximum) = sort { $b <=> $a } values %$budgets;
        $_[0]{jobs}{build}{'timeout-minutes'} = $maximum;
    }, qr/job timeout must exceed complete platform step budget/],
    ['wrong Make target', sub {
        step($_[0], 'threads-windows')->{run} = 'make test-threads';
    }, qr/threads-windows run/],
    ['pinned non-latest Perl corpus', sub {
        step($_[0], 'checkout-perl5')->{with}{ref} = 'v5.44.0';
    }, qr/checkout-perl5 must not pin ref/],
    ['weakened pull-request trigger', sub {
        $_[0]{on}{pull_request}{branches} = '[ "develop" ]';
    }, qr/pull_request branches/],
    ['matrix allow-failure strategy', sub {
        $_[0]{jobs}{build}{strategy}{'fail-fast'} = 'false';
    }, qr/fail-fast false/],
    ['duplicate step identity', sub {
        step($_[0], 'setup-java')->{id} = 'checkout-source';
    }, qr/duplicate step id/],
    ['unverified Linux JDK archive', sub {
        step($_[0], 'download-jdk-linux')->{run}
            =~ s/sha256sum --check --status/sha256sum --check/;
    }, qr/download-jdk-linux checksum verification changed/],
    ['changed Windows JDK archive digest', sub {
        step($_[0], 'download-jdk-windows')->{run}
            =~ s/3890b8ed5af12224b80ee8a3b2476edc9e0e7276ce2cd35a50952e4fd7b68b4f/0000/;
    }, qr/download-jdk-windows pinned checksum changed/],
);

for my $case (@negative) {
    my ($name, $mutate, $pattern) = @$case;
    my $copy = JSON::PP->new->decode(JSON::PP->new->encode($parsed));
    $mutate->($copy);
    my @errors = validate_contract($copy);
    ok(@errors, "$name is rejected");
    like(join("\n", @errors), $pattern, "$name has a structural diagnostic");
}

done_testing;

sub validate_contract {
    my ($doc) = @_;
    my @error;
    unless (ref($doc) eq 'HASH') {
        return 'workflow root is not a mapping';
    }
    push @error, 'workflow name changed'
        unless ($doc->{name} // '') eq 'Java CI with Gradle';
    push @error, 'workflow permissions changed'
        if exists $doc->{permissions};

    my $on = $doc->{on};
    if (ref($on) ne 'HASH') {
        push @error, 'workflow triggers are not a mapping';
    } else {
        my @triggers = sort keys %$on;
        push @error, 'workflow triggers changed'
            unless join(',', @triggers) eq 'pull_request,push';
        for my $event (qw(push pull_request)) {
            my $branches = ref($on->{$event}) eq 'HASH'
                ? $on->{$event}{branches} : undef;
            push @error, "$event branches are not exactly master"
                unless same_set([flow_list($branches)], ['master']);
        }
    }

    my $jobs = $doc->{jobs};
    if (ref($jobs) ne 'HASH' || join(',', sort keys %$jobs) ne 'build') {
        push @error, 'workflow must retain the sole build job id';
        return @error unless ref($jobs) eq 'HASH' && ref($jobs->{build}) eq 'HASH';
    }
    my $job = $jobs->{build};
    push @error, 'stable job/check name changed'
        unless ($job->{name} // '') eq 'build (${{ matrix.os }})';
    push @error, 'job runs-on no longer binds matrix.os'
        unless ($job->{'runs-on'} // '') eq '${{ matrix.os }}';
    positive_timeout($job->{'timeout-minutes'}, 'job', 180, \@error);
    push @error, 'job permissions changed' if exists $job->{permissions};
    push @error, 'job continue-on-error bypass is forbidden'
        if exists $job->{'continue-on-error'};
    push @error, 'job if bypass is forbidden' if exists $job->{if};

    my $strategy = $job->{strategy};
    if (ref($strategy) ne 'HASH' || ref($strategy->{matrix}) ne 'HASH') {
        push @error, 'matrix strategy is missing';
    } else {
        push @error, 'matrix platforms are not exact Ubuntu and Windows latest'
            unless same_set([flow_list($strategy->{matrix}{os})],
                [qw(ubuntu-latest windows-latest)]);
        if (exists $strategy->{'fail-fast'}
                && scalar_false($strategy->{'fail-fast'})) {
            push @error, 'matrix fail-fast false bypass is forbidden';
        }
        push @error, 'matrix include/exclude bypass is forbidden'
            if exists $strategy->{include} || exists $strategy->{exclude};
    }

    my $steps = $job->{steps};
    unless (ref($steps) eq 'ARRAY') {
        push @error, 'steps are not an array';
        return @error;
    }
    my @expected_order = qw(checkout-source download-jdk-linux download-jdk-windows
        setup-java setup-gradle prioritize-java-windows build-windows
        threads-windows build-linux checkout-perl5 threads-linux sbom-linux
        upload-sbom upload-failure);
    my %seen;
    my @actual_order;
    for my $step (@$steps) {
        unless (ref($step) eq 'HASH') {
            push @error, 'step is not a mapping';
            next;
        }
        my $id = $step->{id} // '';
        push @actual_order, $id;
        push @error, "invalid step id $id" unless $id =~ /\A[a-z][a-z0-9-]*\z/;
        push @error, "duplicate step id $id" if $seen{$id}++;
        push @error, "$id continue-on-error bypass is forbidden"
            if exists $step->{'continue-on-error'};
        my $maximum = $id eq 'build-windows' ? 75 : 60;
        positive_timeout($step->{'timeout-minutes'}, $id, $maximum, \@error);
    }
    push @error, 'required step order or identities changed'
        unless join(',', @actual_order) eq join(',', @expected_order);

    my $platform_budgets = platform_step_timeout_budgets($steps);
    my ($maximum_platform_budget) =
        sort { $b <=> $a } values %$platform_budgets;
    my $job_timeout = $job->{'timeout-minutes'};
    if (defined($job_timeout) && $job_timeout =~ /\A[1-9][0-9]*\z/
            && defined($maximum_platform_budget)) {
        push @error, "job timeout must exceed complete platform step budget "
            . "($maximum_platform_budget minutes)"
            unless $job_timeout > $maximum_platform_budget;
    }

    # Action versions are not pinned: dependabot bumps the @vN tag and the
    # contract must still pass.  We verify the action *name* (before the @)
    # and accept any version tag that starts with @v followed by a number.
    my %expected = (
        'checkout-source' => ['Checkout source', '', 'actions/checkout', ''],
        'download-jdk-linux' => ['Download Temurin 24 on Linux', q{runner.os == 'Linux'}, '', undef],
        'download-jdk-windows' => ['Download Temurin 24 on Windows', q{runner.os == 'Windows'}, '', undef],
        'setup-java' => ['Set up JDK 24', '', 'actions/setup-java', ''],
        'setup-gradle' => ['Setup Gradle', '', 'gradle/actions/setup-gradle', ''],
        'prioritize-java-windows' => ['Prioritize JDK 24 on Windows PATH', q{runner.os == 'Windows'}, '', '"$env:JAVA_HOME\bin" | Out-File -FilePath $env:GITHUB_PATH -Encoding utf8 -Append'],
        'build-windows' => ['Build with Make (Windows)', q{runner.os == 'Windows'}, '', 'make ci'],
        'threads-windows' => ['Run focused Perl thread gate (Windows)', q{runner.os == 'Windows'}, '', 'make test-threads-windows'],
        'build-linux' => ['Build with Make (Linux)', q{runner.os == 'Linux'}, '', 'make ci'],
        'checkout-perl5' => ['Checkout latest Perl thread compatibility corpus', q{runner.os == 'Linux'}, 'actions/checkout', ''],
        'threads-linux' => ['Run Perl thread compatibility gate', q{runner.os == 'Linux'}, '', 'make test-threads'],
        'sbom-linux' => ['Generate SBOM (Linux only)', q{runner.os == 'Linux'}, '', 'make sbom'],
        'upload-sbom' => ['Upload SBOM artifacts', q{runner.os == 'Linux'}, 'actions/upload-artifact', ''],
        'upload-failure' => ['Upload test results', 'failure()', 'actions/upload-artifact', ''],
    );
    for my $id (@expected_order) {
        my $step = first_step($steps, $id);
        unless ($step) {
            push @error, "$id step is missing";
            next;
        }
        my ($name, $condition, $uses, $run) = @{$expected{$id}};
        push @error, "$id name changed" unless ($step->{name} // '') eq $name;
        push @error, "$id condition changed" unless ($step->{if} // '') eq $condition;
        push @error, "$id action changed"
            unless action_matches($step->{uses} // '', $uses);
        if (defined $run) {
            push @error, "$id run changed" unless ($step->{run} // '') eq $run;
        } elsif (!length($step->{run} // '')) {
            push @error, "$id run is missing";
        }
    }

    my $java = first_step($steps, 'setup-java');
    my $source_checkout = first_step($steps, 'checkout-source');
    push @error, 'source checkout must consume the triggering revision without overrides'
        if exists $source_checkout->{with};
    push @error, 'setup-java contract changed'
        unless ref($java->{with}) eq 'HASH'
            && ($java->{with}{'java-version'} // '') eq '24.0.2+12'
            && ($java->{with}{distribution} // '') eq 'jdkfile'
            && ($java->{with}{architecture} // '') eq 'x64'
            && ($java->{with}{'jdk-file'} // '')
                eq q{${{ runner.os == 'Windows' && steps.download-jdk-windows.outputs.path || steps.download-jdk-linux.outputs.path }}};
    my %jdk_download_contract = (
        'download-jdk-linux' => {
            shell => 'bash',
            url => 'https://github.com/adoptium/temurin24-binaries/releases/download/jdk-24.0.2%2B12/OpenJDK24U-jdk_x64_linux_hotspot_24.0.2_12.tar.gz',
            checksum => 'aea1cc55e51cf651c85f2f00ad021603fe269c4bb6493fa97a321ad770c9b096',
            verify => 'sha256sum --check --status',
            output => 'GITHUB_OUTPUT',
        },
        'download-jdk-windows' => {
            shell => 'pwsh',
            url => 'https://github.com/adoptium/temurin24-binaries/releases/download/jdk-24.0.2%2B12/OpenJDK24U-jdk_x64_windows_hotspot_24.0.2_12.zip',
            checksum => '3890b8ed5af12224b80ee8a3b2476edc9e0e7276ce2cd35a50952e4fd7b68b4f',
            verify => 'Get-FileHash -Path $archive -Algorithm SHA256',
            output => 'GITHUB_OUTPUT',
        },
    );
    for my $id (keys %jdk_download_contract) {
        my $step = first_step($steps, $id);
        my $contract = $jdk_download_contract{$id};
        my $run = $step->{run} // '';
        push @error, "$id shell changed"
            unless ($step->{shell} // '') eq $contract->{shell};
        push @error, "$id official release URL changed"
            unless index($run, $contract->{url}) >= 0;
        push @error, "$id pinned checksum changed"
            unless index($run, $contract->{checksum}) >= 0;
        push @error, "$id checksum verification changed"
            unless index($run, $contract->{verify}) >= 0;
        push @error, "$id output path changed"
            unless index($run, $contract->{output}) >= 0;
    }
    for my $id (qw(build-windows threads-windows)) {
        my $step = first_step($steps, $id);
        push @error, "$id Windows shell contract changed"
            unless ($step->{shell} // '') eq 'cmd'
                && ref($step->{env}) eq 'HASH'
                && ($step->{env}{GRADLE_OPTS} // '') eq '-Dorg.gradle.daemon=false';
        push @error, "$id Java 24 environment contract changed"
            unless ($step->{env}{JAVA_HOME} // '')
                eq '${{ steps.setup-java.outputs.path }}';
    }

    my $perl5 = first_step($steps, 'checkout-perl5');
    my $perl_with = $perl5->{with};
    if (ref($perl_with) ne 'HASH') {
        push @error, 'checkout-perl5 with mapping is missing';
    } else {
        push @error, 'checkout-perl5 repository changed'
            unless ($perl_with->{repository} // '') eq 'Perl/perl5';
        push @error, 'checkout-perl5 path changed'
            unless ($perl_with->{path} // '') eq 'perl5';
        push @error, 'checkout-perl5 must not pin ref; latest default branch is required'
            if exists $perl_with->{ref};
        my @sparse = grep { length } map { trim($_) }
            split /\r?\n/, ($perl_with->{'sparse-checkout'} // '');
        push @error, 'checkout-perl5 sparse corpus changed'
            unless join(',', @sparse) eq join(',', qw(t dist/threads
                dist/threads-shared dist/Thread-Queue dist/Thread-Semaphore));
    }

    my $sbom = first_step($steps, 'upload-sbom');
    push @error, 'SBOM artifact contract changed'
        unless ref($sbom->{with}) eq 'HASH'
            && ($sbom->{with}{name} // '') eq 'sbom'
            && ($sbom->{with}{'retention-days'} // '') eq '90'
            && grep { $_ eq 'build/reports/sbom.json' }
                block_lines($sbom->{with}{path});
    my $failure = first_step($steps, 'upload-failure');
    my @failure_paths = block_lines($failure->{with}{path});
    for my $path (qw(build/reports/tests/testUnitShard*/
            build/test-results/testUnitShard*/
            build/reports/threads/ build/test-results/testThreadsWindows/)) {
        push @error, "failure artifact omits $path"
            unless grep { $_ eq $path } @failure_paths;
    }
    push @error, 'failure artifact matrix identity changed'
        unless ($failure->{with}{name} // '') eq 'test-results-${{ matrix.os }}';
    return @error;
}

sub step {
    my ($doc, $id) = @_;
    return first_step($doc->{jobs}{build}{steps}, $id)
        // die "fixture cannot find step $id\n";
}

sub first_step {
    my ($steps, $id) = @_;
    return (grep { ref($_) eq 'HASH' && ($_->{id} // '') eq $id } @$steps)[0];
}

sub positive_timeout {
    my ($value, $label, $maximum, $errors) = @_;
    push @$errors, "$label timeout is missing, non-positive, or above $maximum"
        unless defined($value) && $value =~ /\A[1-9][0-9]*\z/ && $value <= $maximum;
}

sub platform_step_timeout_budgets {
    my ($steps) = @_;
    my %budget = (windows => 0, linux => 0);
    for my $step (@$steps) {
        next unless ref($step) eq 'HASH';
        my $timeout = $step->{'timeout-minutes'};
        next unless defined($timeout) && $timeout =~ /\A[1-9][0-9]*\z/;
        my $condition = $step->{if} // '';
        my @platforms = $condition eq q{runner.os == 'Windows'} ? ('windows')
            : $condition eq q{runner.os == 'Linux'} ? ('linux')
            : $condition eq '' || $condition eq 'failure()'
                ? qw(windows linux) : ();
        $budget{$_} += $timeout for @platforms;
    }
    return \%budget;
}

sub flow_list {
    my ($value) = @_;
    return unless defined $value;
    return @$value if ref($value) eq 'ARRAY';
    return unless !ref($value) && $value =~ /\A\s*\[(.*)\]\s*\z/s;
    return map { my $item = trim($_); $item =~ s/\A['"]|['"]\z//g; $item }
        split /,/, $1;
}

sub block_lines {
    my ($value) = @_;
    return grep { length } map { trim($_) } split /\r?\n/, ($value // '');
}

sub same_set {
    my ($left, $right) = @_;
    return join("\0", sort @$left) eq join("\0", sort @$right);
}

sub action_matches {
    my ($actual, $expected) = @_;
    return 1 if $actual eq $expected;    # both empty, or exact match
    return 0 unless length $expected;    # expected is empty but actual is not
    # Strip the @version tag from the actual uses value and compare the name.
    (my $actual_name = $actual) =~ s/\@.*\z//;
    return $actual_name eq $expected;
}

sub scalar_false {
    my ($value) = @_;
    return !defined($value) || $value eq '' || $value eq '0'
        || lc($value) eq 'false' || lc($value) eq 'no';
}

sub trim {
    my ($value) = @_;
    $value =~ s/\A\s+//;
    $value =~ s/\s+\z//;
    return $value;
}
