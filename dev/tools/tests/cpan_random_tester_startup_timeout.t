use strict;
use warnings;

use File::Copy qw(copy);
use File::Path qw(make_path remove_tree);
use File::Spec;
use File::Temp qw(tempdir);
use FindBin;
use IO::Compress::Gzip qw(gzip $GzipError);
use Test::More;

plan skip_all => 'the CPAN tester uses Unix process groups'
    if $^O eq 'MSWin32';
plan skip_all => 'the CPAN tester requires gzcat'
    unless system('command -v gzcat >/dev/null 2>&1') == 0;

my $tool = File::Spec->rel2abs(File::Spec->catfile(
    $FindBin::Bin, '..', 'cpan_random_tester.pl',
));
my $temporary = tempdir(CLEANUP => 1);
my $module = 'Example::Target';
my $index = "$module 1.0 A/AU/AUTHOR/Example-Target-1.0.tar.gz\n";

sub run_fixture {
    my ($phase, @options) = @_;
    my $project = "$temporary/$phase";
    my $tools = "$project/dev/tools";
    my $reports = "$project/dev/cpan-reports";
    local $ENV{HOME} = "$project/home";
    local $ENV{CPAN_TESTER_FIXTURE_PHASE} = $phase;
    my $index_dir = "$ENV{HOME}/.cpan/sources/modules";
    make_path($tools, $reports, $index_dir);
    gzip \$index => "$index_dir/02packages.details.txt.gz" or die $GzipError;
    copy($tool, "$tools/cpan_random_tester.pl") or die "Cannot copy tester: $!";

    my $launcher = "$project/jcpan";
    open my $fixture, '>', $launcher or die "Cannot create fixture launcher: $!";
    print {$fixture} <<'LAUNCHER';
#!/bin/sh
echo "Reading '/cache/sources/modules/02packages.details.txt.gz'"
case "$CPAN_TESTER_FIXTURE_PHASE" in
    startup)
        echo "................."
        ;;
    test)
        echo "............................................................................DONE"
        echo "Running test for module 'Example::Target'"
        echo "Running make test for A/AU/AUTHOR/Example-Target-1.0.tar.gz"
        ;;
    install)
        echo "............................................................................DONE"
        echo "Running install for module 'Example::Target'"
        ;;
esac
exec sleep 20
LAUNCHER
    close $fixture or die "Cannot close fixture launcher: $!";
    chmod 0755, $launcher or die "Cannot make fixture executable: $!";

    my $pid = open my $run, '-|', $^X, "$tools/cpan_random_tester.pl",
        '--modules', $module, '--timeout', 1, '--activity-grace', 1,
        '--max-runtime', 2, '--perl-oracle', 'never', '--strict-exit', @options
        or die "Cannot run CPAN tester: $!";
    my $output = do { local $/; <$run> };
    close $run;
    my $exit_code = $? >> 8;

    if ($output =~ m{^Logs:\s+(/tmp/cpan_random_logs/\d{8}-\d{6}-\Q$pid\E)/\s*$}m) {
        remove_tree($1);
    }
    my $failures = '';
    if (open my $failure_file, '<', "$reports/cpan-compatibility-fail.dat") {
        $failures = do { local $/; <$failure_file> } // '';
        close $failure_file;
    }
    return ($exit_code, $output, $failures);
}

my ($startup_exit, $startup_output, $startup_failures) = run_fixture('startup');
is($startup_exit, 1, 'a strict target fails when CPAN never selects a module');
like($startup_output, qr/not tested: CPAN timed out before selecting a module/i,
    'the timeout is attributed to CPAN startup');
like($startup_output, qr/Not tested: 1 targets/, 'startup timeout counts as not tested');
unlike($startup_failures, qr/^\Q$module\E\t/m,
    'startup timeout is absent from compatibility failures');

for my $phase (qw(test install)) {
    my @options = $phase eq 'install' ? ('--install') : ();
    my ($exit, $output, $failures) = run_fixture($phase, @options);
    is($exit, 1, "strict exit still fails after CPAN selects a module for $phase");
    like($failures, qr/^\Q$module\E\tFAIL\t\t\tTIMEOUT/m,
        "timeout during $phase remains a compatibility failure");
    unlike($output, qr/before selecting a module/i,
        "timeout during $phase is attributed to the selected target");
}

done_testing;
