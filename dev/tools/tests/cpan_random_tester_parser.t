use strict;
use warnings;

use File::Spec;
use File::Temp qw(tempfile);
use FindBin;
use Test::More;

our %dist_to_canonical_module;

my $root = File::Spec->rel2abs(
    File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
my $tool = File::Spec->catfile($root, 'dev', 'tools', 'cpan_random_tester.pl');

open my $fh, '<', $tool or die "cannot read $tool: $!";
my $source = do { local $/; <$fh> };
close $fh or die "cannot close $tool: $!";

like($source, qr/\$DEFAULT_MAX_RUNTIME\s*=\s*10800/,
    'CPAN acceptance target hard cap permits three-hour suites');
like($source, qr/'DBIx::Class'\s*=>\s*9000/,
    'DBIx::Class acceptance suite has a longer no-output window');
like($source, qr/'Excel::Writer::XLSX'\s*=>\s*10800/,
    'Excel::Writer::XLSX acceptance suite has a longer no-output window');

for my $launcher (qw(jcpan jcpan.bat)) {
    my $path = File::Spec->catfile($root, $launcher);
    open my $launcher_fh, '<', $path or die "cannot read $path: $!";
    my $launcher_source = do { local $/; <$launcher_fh> };
    close $launcher_fh or die "cannot close $path: $!";
    like($launcher_source, qr/JPERL_TEST_TIMEOUT(?:=|:-)1800/,
        "$launcher uses a 30-minute per-test timeout by default");
}

my ($parser_source) = $source =~ /(sub parse_all_module_results \{.*?)(?=\n# Helpers)/s;
ok(defined $parser_source, 'extracted the CPAN result parser');
eval $parser_source;
die "cannot load CPAN result parser: $@" if $@;

for my $pattern (
    qr/(sub categorize_error \{.*?)(?=\n\nsub pass_percentage)/s,
    qr/(sub classify_output_error_from_file \{.*?)(?=\n# ──)/s,
    qr/(sub fail_event_line \{.*?)(?=\nsub should_skip_selected_module)/s,
) {
    my ($section) = $source =~ $pattern;
    die "cannot extract helper for $pattern" unless defined $section;
    eval $section;
    die "cannot load helper: $@" if $@;
}

my ($marker_source) = $source =~ /(sub failure_marker_from_log_line \{.*?)(?=\nsub failure_category_counts)/s;
ok(defined $marker_source, 'extracted failure marker helpers');
eval $marker_source;
die "cannot load failure marker helpers: $@" if $@;

my ($target_result_source) = $source =~ /(sub target_result_for_module \{.*?)(?=\nsub parse_all_module_results)/s;
ok(defined $target_result_source, 'extracted strict target result matching');
eval $target_result_source;
die "cannot load strict target result matcher: $@" if $@;
my $alias_target_result = target_result_for_module(
    'Mojolicious',
    [{ module => 'Mojo', dist => 'Mojolicious-9.49', status => 'PASS' }],
    { Mojolicious => 'S/SR/SRI/Mojolicious-9.49.tar.gz' },
);
is($alias_target_result->{status}, 'PASS',
    'strict target matching accepts the selected distribution under its canonical alias');

my ($canonical_source) = $source =~ /(sub canonical_module_for_archive \{.*?)(?=\n# CPAN namespace resolution)/s;
ok(defined $canonical_source, 'extracted archive canonical-module normalization');
eval $canonical_source;
die "cannot load archive canonical-module normalization: $@" if $@;

my %historical_pass = (
    'EasyDB.0.5b2' => { status => 'PASS', date => '2026-09-12' },
);
normalize_report_module_aliases(
    \%historical_pass,
    { EasyDB => 'G/GA/GABY/EasyDB.0.5b2.tgz' },
    { 'EasyDB.0.5b2' => 'EasyDB' },
);
is_deeply(
    \%historical_pass,
    { EasyDB => { status => 'PASS', date => '2026-09-12' } },
    'historical archive-name report entries migrate to the indexed module name',
);

my %renamed_module_pass = (
    'Algorithm::BellmanFord' => { status => 'PASS', date => '2026-09-20' },
);
normalize_report_module_aliases(
    \%renamed_module_pass,
    { BellmanFord => 'R/RO/ROHANK/Algorithm-BellmanFord-0.03.tar.gz' },
    { 'Algorithm-BellmanFord-0.03' => 'BellmanFord' },
);
is_deeply(
    \%renamed_module_pass,
    { BellmanFord => { status => 'PASS', date => '2026-09-20' } },
    'stale report module names migrate through their unique indexed distribution',
);

is(
    canonical_module_for_report_name(
        'Algorithm::BellmanFord',
        { BellmanFord => 'R/RO/ROHANK/Algorithm-BellmanFord-0.03.tar.gz' },
        {
            'Algorithm-BellmanFord-0.03' => 'BellmanFord',
            'Algorithm-BellmanFord-1.00' => 'Other::BellmanFord',
        },
    ),
    undef,
    'ambiguous distribution matches do not rewrite report module names',
);

my ($unresolved_source) = $source =~ /(sub cpan_unresolved_selector_reason_from_file \{.*?)(?=\n\n# Recognize a failed fetch)/s;
ok(defined $unresolved_source, 'extracted CPAN selector resolution classifier');
eval $unresolved_source;
die "cannot load CPAN selector resolution classifier: $@" if $@;

my $unresolved_text = <<'LOG';
>(error): Could not expand [EasyDB.0.5b2]. Check the module name.
>(error): Skipping EasyDB.0.5b2 because I couldn't find a matching namespace.
LOG
my ($unresolved_fh, $unresolved_path) = tempfile();
print {$unresolved_fh} $unresolved_text;
close $unresolved_fh or die "cannot close $unresolved_path: $!";
is(
    cpan_unresolved_selector_reason_from_file($unresolved_path, 'EasyDB.0.5b2'),
    'CPAN could not resolve module selector',
    'CPAN namespace expansion failure is recognized as not tested',
);
is(
    cpan_unresolved_selector_reason_from_file($unresolved_path, 'EasyDB'),
    '',
    'namespace failure for a different selector is not attributed to this target',
);

my ($download_source) = $source =~ /(sub cpan_target_download_failure_from_file \{.*?)(?=\n\n# Parse --modules)/s;
ok(defined $download_source, 'extracted CPAN target download failure classifier');
eval $download_source;
die "cannot load CPAN target download failure classifier: $@" if $@;

my $download_failure = <<'LOG';
Running test for module 'Leading::Zeros'
Fetching with HTTP::Tiny:
https://www.cpan.org/authors/id/D/DC/DCONWAY/Leading-Zeros-0.0.2.tar.gz
HTTP::Tiny failed with an internal error: No route to host
Giving up on '/Users/test/.cpan/sources/authors/id/D/DC/DCONWAY/Leading-Zeros-0.0.2.tar.gz'
LOG
my ($download_fh, $download_path) = tempfile();
print {$download_fh} $download_failure;
close $download_fh or die "cannot close $download_path: $!";
is(
    cpan_target_download_failure_from_file(
        $download_path, 'Leading::Zeros',
        'D/DC/DCONWAY/Leading-Zeros-0.0.2.tar.gz',
    ),
    'No route to host',
    'target source download failures are reported as not tested with the cause',
);
is(
    cpan_target_download_failure_from_file(
        $download_path, 'Other::Module',
        'O/OT/OTHER/Other-Module-1.0.tar.gz',
    ),
    '',
    'a failed download is not attributed to a different selected distribution',
);
my ($incomplete_download_fh, $incomplete_download_path) = tempfile();
print {$incomplete_download_fh} "HTTP::Tiny failed with an internal error: No route to host\n";
close $incomplete_download_fh or die "cannot close $incomplete_download_path: $!";
is(
    cpan_target_download_failure_from_file(
        $incomplete_download_path, 'Leading::Zeros',
        'D/DC/DCONWAY/Leading-Zeros-0.0.2.tar.gz',
    ),
    '',
    'a transient message without CPAN abandoning the target archive is inconclusive',
);

my $easydb_success = <<'LOG';
Running test for module 'EasyDB'
Checksum for /tmp/cpan/sources/authors/id/G/GA/GABY/EasyDB.0.5b2.tgz ok
Running make test for G/GA/GABY/EasyDB.0.5b2.tgz
All tests successful.
Files=1, Tests=3
Result: PASS
  /usr/bin/make test -- OK
LOG
my @easydb_result = parse_all_module_results(
    $easydb_success,
    { 'EasyDB.0.5b2' => 'EasyDB' },
);
is($easydb_result[0]{module}, 'EasyDB',
    'CPAN index mapping beats archive-name heuristics for dotted release names');

is(canonical_module_for_archive('FASTAid-v0.0.4'), 'FASTAid',
    'versioned archive names with a v-prefix retain the real module name');

my ($limit_source) = $source =~ /(sub effective_timeout_limits \{.*?)(?=\n# ─)/s;
ok(defined $limit_source, 'extracted timeout-limit calculation');
eval $limit_source;
die "cannot load timeout-limit calculation: $@" if $@;

my ($timeout_source) = $source =~ /(sub record_target_timeout \{.*?)(?=\n\n# Run a standard-Perl oracle)/s;
ok(defined $timeout_source, 'extracted timeout-result reconciliation');
eval $timeout_source;
die "cannot load timeout-result reconciliation: $@" if $@;

my ($percentage_source) = $source =~ /(sub pass_percentage \{.*?)(?=\n\nsub cutoff_date_for_days_ago)/s;
ok(defined $percentage_source, 'extracted pass percentage calculation');
eval $percentage_source;
die "cannot load pass percentage calculation: $@" if $@;

my $output = <<'LOG';
Running test for module 'POE::Loop::Gtk'
Checksum for /tmp/cpan/sources/authors/id/R/RC/RCAPUTO/POE-Loop-Gtk-1.306.tar.gz ok
---- Unsatisfied dependencies detected during ----
    POE::Test::Loops [configure_requires]
Running test for module 'POE::Test::Loops'
Checksum for /tmp/cpan/sources/authors/id/R/RC/RCAPUTO/POE-Test-Loops-1.360.tar.gz ok
Configuring R/RC/RCAPUTO/POE-Test-Loops-1.360.tar.gz with Makefile.PL
Running make for R/RC/RCAPUTO/POE-Test-Loops-1.360.tar.gz
  Skipping dependency tests; use --strict-dependency-tests to enable them
Configuring R/RC/RCAPUTO/POE-Loop-Gtk-1.306.tar.gz with Makefile.PL
Running make test for R/RC/RCAPUTO/POE-Loop-Gtk-1.306.tar.gz
Result: FAIL
make test -- NOT OK
LOG

my @results = parse_all_module_results($output);
is_deeply(
    [map { $_->{module} } @results],
    ['POE::Loop::Gtk'],
    'a target test block remains associated with its target after dependency discovery',
);
is($results[0]{status}, 'FAIL', 'target test failure is retained');

my $alias_output = <<'LOG';
Running test for module 'Text::Template::Base'
Checksum for /tmp/cpan/sources/authors/id/O/OP/OPI/Text-Template-Library-0.04.tar.gz ok
Configuring O/OP/OPI/Text-Template-Library-0.04.tar.gz with Makefile.PL
Running make test for OPI/Text-Template-Library-0.04.tar.gz
Result: FAIL
make test -- NOT OK
LOG

my %canonical_modules = (
    'Text-Template-Library-0.04' => 'Text::Template::Library',
);
my @alias_results = parse_all_module_results($alias_output, \%canonical_modules);
is_deeply(
    [map { $_->{module} } @alias_results],
    ['Text::Template::Library'],
    'test result is attributed to the distribution canonical module, not an alias',
);

my ($alias_log_fh, $alias_log_path) = tempfile();
print {$alias_log_fh} $alias_output;
close $alias_log_fh or die "cannot close $alias_log_path: $!";
my @streamed_alias_results = parse_all_module_results_from_file(
    $alias_log_path, \%canonical_modules);
is_deeply(
    [map { $_->{module} } @streamed_alias_results],
    ['Text::Template::Library'],
    'streaming parser attributes aliases to the distribution canonical module',
);

my ($log_fh, $log_path) = tempfile();
print {$log_fh} $output;
close $log_fh or die "cannot close $log_path: $!";
my @streamed_results = parse_all_module_results_from_file($log_path);
is_deeply(
    [map { $_->{module} } @streamed_results],
    ['POE::Loop::Gtk'],
    'streaming parser preserves the target association too',
);

my $tgz_success = <<'LOG';
Running test for module 'Statistics::Burst'
Checksum for /tmp/cpan/sources/authors/id/T/TO/TOMMIE/Statistics-Burst-0.2.tgz ok
Configuring T/TO/TOMMIE/Statistics-Burst-0.2.tgz with Makefile.PL
Running make test for TOMMIE/Statistics-Burst-0.2.tgz
t/Statistics-Burst.t .. ok
All tests successful.
Files=1, Tests=3
Result: PASS
  /usr/bin/make test -- OK
LOG

my @tgz_memory_results = parse_all_module_results($tgz_success);
is($tgz_memory_results[0]{status}, 'PASS',
    'in-memory parser recognizes a successful CPAN .tgz test');

my ($tgz_log_fh, $tgz_log_path) = tempfile();
print {$tgz_log_fh} $tgz_success;
close $tgz_log_fh or die "cannot close $tgz_log_path: $!";
my @tgz_results = parse_all_module_results_from_file($tgz_log_path);
is_deeply(
    [map { $_->{module} } @tgz_results],
    ['Statistics::Burst'],
    'streaming parser recognizes CPAN .tgz test archives',
);
is($tgz_results[0]{status}, 'PASS',
    'successful CPAN .tgz test is recorded as a pass');
is($tgz_results[0]{tests}, 3,
    'successful CPAN .tgz test retains its test count');

my $build_failure_after_dependency = <<'LOG';
Running test for module 'Marpa::R2'
Checksum for /tmp/cpan/sources/authors/id/J/JK/JKEGL/Marpa-R2-14.000000.tar.gz ok
---- Unsatisfied dependencies detected during ----
    PPI [configure_requires]
Running test for module 'PPI'
Checksum for /tmp/cpan/sources/authors/id/M/MI/MITHALDU/PPI-1.291.tar.gz ok
Configuring M/MI/MITHALDU/PPI-1.291.tar.gz with Makefile.PL
Running make for M/MI/MITHALDU/PPI-1.291.tar.gz
  /usr/bin/make -- OK
Configuring J/JK/JKEGL/Marpa-R2-14.000000.tar.gz with Build.PL
Running Build for J/JK/JKEGL/Marpa-R2-14.000000.tar.gz
  /tmp/jperl Build -- NOT OK
LOG

my @build_results = parse_all_module_results($build_failure_after_dependency);
is_deeply(
    [map { $_->{module} } @build_results],
    ['Marpa::R2'],
    'parent build failure is not attributed to the completed dependency',
);
is($build_results[0]{error}, 'Build failed', 'parent build failure is retained');

my ($build_log_fh, $build_log_path) = tempfile();
print {$build_log_fh} $build_failure_after_dependency;
close $build_log_fh or die "cannot close $build_log_path: $!";
my @streamed_build_results = parse_all_module_results_from_file($build_log_path);
is_deeply(
    [map { $_->{module} } @streamed_build_results],
    ['Marpa::R2'],
    'streaming parser attributes resumed-parent build failure correctly',
);

my $make_failure_without_makefile = <<'LOG';
Running test for module 'OSUtil'
Checksum for /tmp/cpan/sources/authors/id/E/EH/EHOOD/perlSGML.1997Sep18.tar.gz ok
Configuring E/EH/EHOOD/perlSGML.1997Sep18.tar.gz with Makefile.PL
Running make for E/EH/EHOOD/perlSGML.1997Sep18.tar.gz
make: *** No targets specified and no makefile found.  Stop.
  EHOOD/perlSGML.1997Sep18.tar.gz
  /usr/bin/make -- NOT OK
LOG

my @make_failure_results = parse_all_module_results($make_failure_without_makefile);
is_deeply(
    [map { $_->{module} } @make_failure_results],
    ['OSUtil'],
    'ordinary make failure is attributed to the selected module',
);
is($make_failure_results[0]{status}, 'FAIL',
    'ordinary make failure is recorded as a failure');
is($make_failure_results[0]{error}, 'Make failed',
    'ordinary make failure has a specific error');

my ($make_failure_log_fh, $make_failure_log_path) = tempfile();
print {$make_failure_log_fh} $make_failure_without_makefile;
close $make_failure_log_fh or die "cannot close $make_failure_log_path: $!";
my @streamed_make_failure_results = parse_all_module_results_from_file(
    $make_failure_log_path);
is_deeply(
    [map { $_->{module} } @streamed_make_failure_results],
    ['OSUtil'],
    'streaming parser attributes ordinary make failure correctly',
);
is($streamed_make_failure_results[0]{status}, 'FAIL',
    'streaming parser records ordinary make failure');
is($streamed_make_failure_results[0]{error}, 'Make failed',
    'streaming parser preserves ordinary make failure error');

my $retry_after_missing_prerequisite = <<'LOG';
Running test for module 'Emoji::NationalFlag'
Checksum for /tmp/cpan/sources/authors/id/P/PU/PUNYTAN/Emoji-NationalFlag-0.01.tar.gz ok
Running Build test for PUNYTAN/Emoji-NationalFlag-0.01.tar.gz
Can't locate Locale/Country.pm in @INC
Result: FAIL
---- Unsatisfied dependencies detected during ----
    Locale::Country [test_requires]
Running test for module 'Locale::Country'
Checksum for /tmp/cpan/sources/authors/id/S/SB/SBECK/Locale-Codes-3.90.tar.gz ok
Running Build test for PUNYTAN/Emoji-NationalFlag-0.01.tar.gz
t/basic.t .. ok
All tests successful.
Files=2, Tests=3
Result: PASS
Build test -- OK
LOG

my @retry_results = parse_all_module_results($retry_after_missing_prerequisite);
is_deeply(
    [map { $_->{module} } @retry_results],
    ['Emoji::NationalFlag'],
    'retry replaces the earlier module result',
);
is($retry_results[0]{status}, 'PASS', 'successful retry replaces the stale failure');
is($retry_results[0]{tests}, 3, 'successful retry retains its test count');

my ($retry_log_fh, $retry_log_path) = tempfile();
print {$retry_log_fh} $retry_after_missing_prerequisite;
close $retry_log_fh or die "cannot close $retry_log_path: $!";
my @streamed_retry_results = parse_all_module_results_from_file($retry_log_path);
is_deeply(
    [map { $_->{module} } @streamed_retry_results],
    ['Emoji::NationalFlag'],
    'streaming parser keeps only the retried module result',
);
is($streamed_retry_results[0]{status}, 'PASS',
    'streaming parser uses the successful retry result');

is(pass_percentage(8833, 8277), '51.6',
    'pass percentage excludes skipped and standard-Perl-failed modules');
is(pass_percentage(0, 0), '0.0', 'empty pass/fail denominator is stable');

my %slow = (
    'Syntax::Kamelon' => 4800,
    'DateTime::Event::Holiday::US' => 420,
    'Excel::Writer::XLSX' => 10800,
    'DBIx::Class' => 9000,
    'Image::ExifTool' => 3600,
    'local::lib' => 300,
);
is_deeply(
    [effective_timeout_limits('Excel::Writer::XLSX', 120, 600, 300, \%slow)],
    [10800, 11400],
    'Excel::Writer::XLSX keeps its extended soft limit and idle grace',
);
is_deeply(
    [effective_timeout_limits('DBIx::Class', 120, 600, 300, \%slow)],
    [9000, 9600],
    'DBIx::Class keeps enough time for its full test suite',
);
is_deeply(
    [effective_timeout_limits('Image::ExifTool', 120, 600, 300, \%slow)],
    [3600, 4200],
    'known-slow target keeps its complete soft limit and idle grace',
);
is_deeply(
    [effective_timeout_limits('Ordinary::Module', 120, 600, 300, \%slow)],
    [120, 300],
    'ordinary target retains the requested global hard cap',
);
is_deeply(
    [effective_timeout_limits('Image::ExifTool', 120, 600, 0, \%slow)],
    [3600, 0],
    'disabled hard cap remains disabled for known-slow targets',
);
is_deeply(
    [effective_timeout_limits('local::lib', 120, 600, 300, \%slow)],
    [300, 900],
    'local::lib has enough quiet time for its nested-launch shell checks',
);
is_deeply(
    [effective_timeout_limits('Syntax::Kamelon', 120, 600, 300, \%slow)],
    [4800, 5400],
    'Syntax::Kamelon has enough quiet time for its full syntax test suite',
);
is_deeply(
    [effective_timeout_limits('DateTime::Event::Holiday::US', 120, 600, 300, \%slow)],
    [420, 1020],
    'DateTime holiday recurrence construction gets its measured runtime budget',
);
is_deeply(
    [effective_oracle_timeout_limits(600, 300)],
    [300, 300],
    'standard-Perl oracle cannot exceed the selected target hard cap',
);
is_deeply(
    [effective_oracle_timeout_limits(600, 0)],
    [600, 600],
    'standard-Perl oracle retains its own cap when target hard caps are disabled',
);
is_deeply(
    [effective_oracle_timeout_limits(600, 4200)],
    [600, 600],
    'standard-Perl oracle retains its shorter configured cap for slow targets',
);

my @partial = ({
    module => 'Image::ExifTool', status => 'FAIL',
    tests => undef, pass_count => undef,
    error => 'Unknown test outcome',
});
record_target_timeout(\@partial, 'Image::ExifTool',
    'TIMEOUT (runtime >4200s; last output 1s ago)');
is($partial[0]{error}, 'TIMEOUT (runtime >4200s; last output 1s ago)',
    'timeout replaces an unknown result from a partial target block');

my @definitive = ({
    module => 'Example::Failure', status => 'FAIL',
    tests => 3, pass_count => 2,
    error => '1/3 subtests failed',
});
record_target_timeout(\@definitive, 'Example::Failure',
    'TIMEOUT (runtime >300s; last output 1s ago)');
is($definitive[0]{error}, '1/3 subtests failed',
    'timeout does not hide a definitive harness failure');

my @dependency_only = ({
    module => 'Dependency', status => 'PASS', error => '',
});
record_target_timeout(\@dependency_only, 'Missing::Target',
    'TIMEOUT (runtime >300s; last output 1s ago)');
is_deeply(
    $dependency_only[-1],
    {
        module => 'Missing::Target', status => 'FAIL',
        tests => undef, pass_count => undef,
        error => 'TIMEOUT (runtime >300s; last output 1s ago)',
    },
    'timeout adds a target result when only dependencies were parsed',
);

my $bit_fast_log = <<'END_LOG';
Running test for module 'Bit::Fast'
Checksum for /tmp/cpan/authors/id/D/DM/DMITRI/Bit-Fast-0.01.tar.gz ok
Configuring D/DM/DMITRI/Bit-Fast-0.01.tar.gz with Makefile.PL
XS MODULE: Bit::Fast
This module contains XS/C code. PerlOnJava cannot compile native code.
Running make for D/DM/DMITRI/Bit-Fast-0.01.tar.gz
Running make test for D/DM/DMITRI/Bit-Fast-0.01.tar.gz
t/Bit-Fast.t .. 1/1
Can't load loadable object for module Bit::Fast: no Java XS implementation available at t/Bit-Fast.t line 9.
t/Bit-Fast.t .. Dubious, test returned 255 (wstat 65280, 0xff00)
Failed 1/1 subtests

Test Summary Report
-------------------
t/Bit-Fast.t (Wstat: 65280 (exited 255) Tests: 1 Failed: 1)
  Failed test:  1
  Non-zero exit status: 255
Files=1, Tests=1,  0 wallclock secs ( 0.01 usr  0.00 sys +  0.10 cusr  0.01 csys =  0.12 CPU)
Result: FAIL
Failed 1/1 test programs. 1/1 subtests failed.
  make test -- NOT OK
END_LOG

my @bit_fast_mem = parse_all_module_results($bit_fast_log);
is(scalar @bit_fast_mem, 1, 'Bit::Fast in-memory parser returns one result');
is($bit_fast_mem[0]{status}, 'FAIL', 'Bit::Fast in-memory status is FAIL');
is($bit_fast_mem[0]{error}, 'XS unsupported',
    'Bit::Fast in-memory parser classifies XS failure as XS unsupported');
like(fail_event_line('  - FAIL   ', 'Bit::Fast', $bit_fast_mem[0], undef),
    qr/\[XS unsupported\]/,
    'Bit::Fast in-memory fail_event_line prints [XS unsupported]');

my ($bit_fast_fh, $bit_fast_path) = tempfile();
print {$bit_fast_fh} $bit_fast_log;
close $bit_fast_fh or die "cannot close $bit_fast_path: $!";
my @bit_fast_file = parse_all_module_results_from_file($bit_fast_path);
is(scalar @bit_fast_file, 1, 'Bit::Fast file parser returns one result');
is($bit_fast_file[0]{error}, 'XS unsupported',
    'Bit::Fast file parser classifies XS failure as XS unsupported');
like(fail_event_line('  - FAIL   ', 'Bit::Fast', $bit_fast_file[0], undef),
    qr/\[XS unsupported\]/,
    'Bit::Fast file fail_event_line prints [XS unsupported]');

my $tie_sharelite_log = <<'END_LOG';
Running test for module 'Tie::ShareLite'
Checksum for /tmp/cpan/authors/id/N/NS/NSHAFER/Tie-ShareLite-0.03.tar.gz ok
Configuring N/NS/NSHAFER/Tie-ShareLite-0.03.tar.gz with Makefile.PL
---- Unsatisfied dependencies detected during ----
----      N/NS/NSHAFER/Tie-ShareLite-0.03.tar.gz ----
    IPC::ShareLite [requires]
Running test for module 'IPC::ShareLite'
Checksum for /tmp/cpan/authors/id/A/AN/ANDYA/IPC-ShareLite-0.17.tar.gz ok
Configuring A/AN/ANDYA/IPC-ShareLite-0.17.tar.gz with Makefile.PL
XS MODULE: IPC::ShareLite
This module contains XS/C code. PerlOnJava cannot compile native code.
Running make for N/NS/NSHAFER/Tie-ShareLite-0.03.tar.gz
Running make test for N/NS/NSHAFER/Tie-ShareLite-0.03.tar.gz
PERL_DL_NONLAZY=1 "/usr/bin/jperl" "-Iblib/lib" "-Iblib/arch" test.pl
Can't load loadable object for module IPC::ShareLite: no Java XS implementation available at blib/lib/Tie/ShareLite.pm line 15.
Compilation failed in require at test.pl line 11.
BEGIN failed--compilation aborted at test.pl line 11.
  make test -- NOT OK
END_LOG

my @tie_mem = parse_all_module_results($tie_sharelite_log);
is(scalar @tie_mem, 1, 'Tie::ShareLite in-memory parser returns one result');
is($tie_mem[0]{module}, 'Tie::ShareLite', 'Tie::ShareLite module name preserved');
is($tie_mem[0]{status}, 'FAIL', 'Tie::ShareLite in-memory status is FAIL');
is($tie_mem[0]{error}, 'XS unsupported',
    'Tie::ShareLite in-memory parser classifies dependency XS load failure as XS unsupported');
like(fail_event_line('  - FAIL   ', 'Tie::ShareLite', $tie_mem[0], undef),
    qr/\[XS unsupported\]/,
    'Tie::ShareLite in-memory fail_event_line prints [XS unsupported]');

my ($tie_fh, $tie_path) = tempfile();
print {$tie_fh} $tie_sharelite_log;
close $tie_fh or die "cannot close $tie_path: $!";
my @tie_file = parse_all_module_results_from_file($tie_path);
is(scalar @tie_file, 1, 'Tie::ShareLite file parser returns one result');
is($tie_file[0]{error}, 'XS unsupported',
    'Tie::ShareLite file parser classifies dependency XS load failure as XS unsupported');

for my $xs_snippet (
    "XS MODULE: Bit::Fast\n",
    "This module contains XS/C code. PerlOnJava cannot compile native code.\n",
    "XS module not supported on PerlOnJava\n",
    "Can't load loadable object for module Bit::Fast: no Java XS implementation available\n",
) {
    is(classify_output_error($xs_snippet), 'XS unsupported',
        'classify_output_error classifies unparsed XS failure as XS unsupported');
    my ($xs_fh, $xs_path) = tempfile();
    print {$xs_fh} $xs_snippet;
    close $xs_fh or die "cannot close $xs_path: $!";
    is(classify_output_error_from_file($xs_path), 'XS unsupported',
        'classify_output_error_from_file classifies unparsed XS failure as XS unsupported');
}

is(classify_output_error("Can't locate Foo/Bar.pm in \@INC\n"), 'Missing: Foo/Bar.pm',
    'classify_output_error preserves non-XS Missing classification');
my ($non_xs_fh, $non_xs_path) = tempfile();
print {$non_xs_fh} "Can't locate Foo/Bar.pm in \@INC\n";
close $non_xs_fh or die "cannot close $non_xs_path: $!";
is(classify_output_error_from_file($non_xs_path), 'Missing: Foo/Bar.pm',
    'classify_output_error_from_file preserves non-XS Missing classification');

done_testing;
