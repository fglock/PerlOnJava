use strict;
use warnings;

use File::Spec;
use File::Temp qw(tempfile);
use FindBin;
use Test::More;

my $tool = File::Spec->rel2abs(File::Spec->catfile(
    $FindBin::Bin, '..', 'cpan_random_tester.pl',
));
open my $fh, '<', $tool or die "cannot read $tool: $!";
my $source = do { local $/; <$fh> };
close $fh or die "cannot close $tool: $!";
for my $pattern (
    qr/(sub target_result_for_module \{.*?)(?=\n# Helpers)/s,
    qr/(sub failure_marker_from_log_line \{.*?)(?=\nsub failure_category_counts)/s,
    qr/(sub apply_standard_perl_oracle \{.*?)(?=\nsub run_standard_perl_oracle)/s,
) {
    my ($section) = $source =~ $pattern;
    die 'cannot find CPAN tester helper' unless defined $section;
    eval $section;
    die $@ if $@;
}

my $target = 'Example::Native';
my $partial_log = <<'LOG';
Running test for module 'Example::Native'
Checksum for /cache/Example-Native-0.1.tar.gz ok
Running install for module 'Example::Prerequisite'
Checksum for /cache/Example-Prerequisite-0.1.tar.gz ok
Configuring A/AU/AUTHOR/Example-Prerequisite-0.1.tar.gz with Build.PL
  /opt/perl/bin/perl5.42.2 Build.PL -- NOT OK
LOG
my $resumed_log = $partial_log . "Running Build for A/AU/AUTHOR/Example-Native-0.1.tar.gz\n";
my $jperl_log = $resumed_log . "  /opt/perlonjava/jperl-exec Build -- NOT OK\n";
my $oracle_log = $resumed_log . "  /opt/perl/bin/perl5.42.2 Build -- NOT OK\n";
my $windows_log = $resumed_log . '  "C:\Program Files\Perl\perl.exe" Build -- NOT OK' . "\r\n";

sub parse_streamed {
    my ($log) = @_;
    my ($log_fh, $path) = tempfile(UNLINK => 1);
    print {$log_fh} $log;
    close $log_fh or die "cannot close $path: $!";
    return parse_all_module_results_from_file($path);
}

for my $parser (\&parse_all_module_results, \&parse_streamed) {
    for my $log ($jperl_log, $oracle_log, $windows_log) {
        my @results = $parser->($log);
        my $result = target_result_for_module($target, \@results, {});
        is($result->{status}, 'FAIL', 'target build failure is parsed after its prerequisite');
        is($result->{error}, 'Build failed', 'failed Build command is distinct from configure failure');
        my $dependency = target_result_for_module('Example::Prerequisite', \@results, {});
        is($dependency->{error}, 'Configure failed', 'failed prerequisite remains separately attributed');
    }

    my @results = $parser->($partial_log);
    ok(!target_result_for_module($target, \@results, {}),
        'a dependency-only failure gives no terminal result for the target');
}

{
    no warnings 'once';
    local *main::run_standard_perl_oracle = sub {
        my @oracle_results = parse_streamed($oracle_log);
        my $result = target_result_for_module($_[0], \@oracle_results, {});
        return ($result->{status} // 'UNAVAILABLE', 'oracle.log');
    };
    my @results = parse_all_module_results($jperl_log);
    my $target_result = target_result_for_module($target, \@results, {});
    if ($target_result) {
        apply_standard_perl_oracle([$target_result], 90);
    }
    is($target_result->{status}, 'PERL_FAIL', 'matching oracle build failure becomes PERL_FAIL');
    is($target_result->{perl_oracle_log}, 'oracle.log', 'the matching oracle log is retained');
}

done_testing;
