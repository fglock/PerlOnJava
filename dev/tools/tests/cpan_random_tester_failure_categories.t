use strict;
use warnings;

use File::Spec;
use FindBin;
use Test::More;

my $root = File::Spec->rel2abs(
    File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
my $tool = File::Spec->catfile($root, 'dev', 'tools', 'cpan_random_tester.pl');

open my $fh, '<', $tool or die "cannot read $tool: $!";
my $source = do { local $/; <$fh> };
close $fh or die "cannot close $tool: $!";

my ($helpers) = $source =~ /(sub categorize_error \{.*?)(?=\n\nsub pass_percentage)/s;
ok(defined $helpers, 'extracted report failure classification helpers');
eval $helpers;
die "cannot load report failure classification helpers: $@" if $@;

is(categorize_error({ error => 'TIMEOUT (runtime >600s)' }), 'Time out',
    'timeouts have a dedicated category');
is(categorize_error({ error => 'XS unsupported' }), 'XS unsupported',
    'unsupported XS has a dedicated category');
is(categorize_error({ error => '3/4 subtests failed' }), 'Some tests fail',
    'test failures have a dedicated category');
is(categorize_error({ error => 'Dependency fail: FFI::Platypus' }), 'Dependency fail',
    'dependency failures have a dedicated category');
is(categorize_error({ error => 'Build failed' }), 'Fail',
    'unclassified failures remain in the general category');

is_deeply([failure_marker_from_log_line('XS MODULE: FFI::Platypus', 'Text::Hunspell::FFI')],
    ['XS unsupported', 'FFI::Platypus'],
    'XS module probe identifies the unsupported module');
is_deeply([failure_marker_from_log_line(
        'This module contains XS/C code. PerlOnJava cannot compile native code.',
        'FFI::Build')],
    ['XS unsupported', 'FFI::Build'],
    'native-code diagnostics identify the current distribution');
is_deeply([failure_marker_from_log_line(
        "Can't locate ExtUtils/Constant.pm in \@INC (you may need to install the ExtUtils::Constant module) at inc/MyBuilder.pm line 3.",
        'File::Copy::clonefile')],
    ['XS unsupported', 'File::Copy::clonefile'],
    'missing ExtUtils::Constant during configure is classified as XS unsupported');
is_deeply([failure_marker_from_log_line(
        'one dependency not OK (FFI::Platypus); additionally test harness failed',
        'Text::Hunspell::FFI')],
    ['Dependency fail', 'Text::Hunspell::FFI', 'FFI::Platypus'],
    'dependency harness diagnostics identify the parent and dependency');

my @results = (
    { module => 'Text::Hunspell::FFI', status => 'FAIL', error => 'test programs failed' },
    { module => 'FFI::Build', status => 'FAIL', error => 'Make failed' },
    { module => 'Passing::Module', status => 'PASS', error => '' },
);
apply_failure_markers_to_results(\@results,
    { 'FFI::Build' => 1 },
    { 'Text::Hunspell::FFI' => 'FFI::Platypus' });
is($results[0]{error}, 'Dependency fail: FFI::Platypus',
    'parent module is reported as a dependency failure');
is($results[1]{error}, 'XS unsupported',
    'failing module is classified as XS unsupported');
is($results[2]{status}, 'PASS', 'failure markers do not alter passing modules');

my %counts = failure_category_counts({
    a => { error => 'Dependency fail: FFI::Platypus' },
    b => { error => 'XS unsupported' },
    c => { error => '2/3 subtests failed' },
    d => { error => 'Build failed' },
});
is_deeply(\%counts, {
    'Some tests fail' => 1,
    'Time out' => 0,
    'XS unsupported' => 1,
    'Dependency fail' => 1,
    'Fail' => 1,
}, 'summary category counts account for every failed module');

done_testing();
