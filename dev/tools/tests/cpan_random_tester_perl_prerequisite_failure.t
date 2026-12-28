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

my $target = 'String::RexxStack::Named';
my $target_dist = 'String-RexxStack-0.3';
my %canonical_modules = ($target_dist => 'String::RexxStack');
my %module_to_dist = ($target => "IOANNIS/$target_dist.tar.gz");
my $configure_log = <<'LOG';
Running test for module 'String::RexxStack::Named'
Checksum for /cache/String-RexxStack-0.3.tar.gz ok
Configuring I/IO/IOANNIS/String-RexxStack-0.3.tar.gz with Build.PL
  /opt/perl/bin/perl Build.PL -- OK
Running install for module 'Example::Prerequisite'
Checksum for /cache/Example-Prerequisite-0.1.tar.gz ok
LOG
my $target_failure_log = $configure_log . <<'LOG';
IOANNIS/String-RexxStack-0.3.tar.gz requires perl '5.6'; you have only 5.044002; giving up
[prereq] -- NOT OK
LOG
my $dependency_failure_log = $configure_log . <<'LOG';
AUTHOR/Example-Prerequisite-0.1.tar.gz requires perl '5.6'; you have only 5.044002; giving up
[prereq] -- NOT OK
LOG
my $download_failure_log = $configure_log . "HTTP 404 fetching prerequisite metadata\n";

sub parse_streamed {
    my ($log, $canonical) = @_;
    my ($log_fh, $path) = tempfile(UNLINK => 1);
    print {$log_fh} $log;
    close $log_fh or die "cannot close $path: $!";
    return parse_all_module_results_from_file($path, $canonical);
}

for my $parser (\&parse_all_module_results, \&parse_streamed) {
    my @results = $parser->($target_failure_log, \%canonical_modules);
    my $target_result = target_result_for_module($target, \@results, \%module_to_dist);
    is($target_result->{status}, 'FAIL', 'archive-qualified prerequisite rejection belongs to the target');
    is($target_result->{error}, 'Perl prerequisite not satisfied', 'requires-perl rejection has its own diagnostic');
    is($target_result->{module}, 'String::RexxStack', 'target alias uses the canonical reporting module');
    is(scalar @results, 1, 'target failure does not create a result for the most recent dependency');

    @results = $parser->($dependency_failure_log, \%canonical_modules);
    ok(!target_result_for_module($target, \@results, \%module_to_dist),
        'a terminal prerequisite rejection for a dependency gives no target result');
    my $dependency_result = target_result_for_module('Example::Prerequisite', \@results, {});
    is($dependency_result->{status}, 'FAIL', 'terminal dependency outcome preserves the dependency association');

    @results = $parser->($download_failure_log, \%canonical_modules);
    is(scalar @results, 0, 'an incomplete download log has no terminal result');
}

{
    no warnings 'once';
    local *main::run_standard_perl_oracle = sub {
        my $oracle_text = $target_failure_log;
        $oracle_text =~ s/5\.044002/5.042002/;
        my @results = parse_streamed($oracle_text, \%canonical_modules);
        my $result = target_result_for_module($target, \@results, \%module_to_dist);
        return ($result->{status} // 'UNAVAILABLE', 'oracle.log');
    };
    my @results = ({ module => $target, status => 'FAIL' });
    apply_standard_perl_oracle(\@results, 90);
    is($results[0]{status}, 'PERL_FAIL', 'matching oracle prerequisite failure becomes PERL_FAIL');
    is($results[0]{perl_oracle_log}, 'oracle.log', 'the matching oracle log is retained');
}

done_testing;
