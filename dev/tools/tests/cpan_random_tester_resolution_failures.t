use strict;
use warnings;

use File::Spec;
use File::Temp qw(tempfile);
use FindBin;
use Test::More;

my $root = File::Spec->rel2abs(
    File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
my $tool = File::Spec->catfile($root, 'dev', 'tools', 'cpan_random_tester.pl');
open my $fh, '<', $tool or die "cannot read $tool: $!";
my $source = do { local $/; <$fh> };
close $fh or die "cannot close $tool: $!";

my ($parser_source) = $source =~ /(sub parse_all_module_results \{.*?)(?=\n# Helpers)/s;
ok(defined $parser_source, 'extracted in-memory and streaming CPAN parsers');
eval $parser_source;
die "cannot load CPAN parsers: $@" if $@;

my ($oracle_source) = $source =~ /(sub apply_standard_perl_oracle \{.*?)(?=\nsub run_standard_perl_oracle)/s;
ok(defined $oracle_source, 'extracted standard Perl oracle result handling');
eval $oracle_source;
die "cannot load standard Perl oracle handling: $@" if $@;

my ($category_source) = $source =~ /(sub categorize_error \{.*?)(?=\nsub failure_marker_from_log_line)/s;
ok(defined $category_source, 'extracted failure category helper');
eval $category_source;
die "cannot load failure category helper: $@" if $@;

my ($marker_source) = $source =~ /(sub failure_marker_from_log_line \{.*?)(?=\nsub failure_category_counts)/s;
ok(defined $marker_source, 'extracted failure marker helpers');
eval $marker_source;
die "cannot load failure marker helpers: $@" if $@;

my $resolver_output = <<'LOG';
Running test for module 'QBit::TWebInterface::Request'
Checksum for /tmp/cpan/sources/authors/id/Q/QU/QUX/QBit-WebInterface-Routing-0.002.tar.gz ok
Configuring Q/QU/QUX/QBit-WebInterface-Routing-0.002.tar.gz with Makefile.PL
Recursive dependency detected: QBit::TWebInterface::Request
[depend] -- NOT OK
LOG
my @resolver_results = parse_all_module_results($resolver_output);
is(scalar @resolver_results, 1,
    'recursive CPAN resolver failure creates a target result');
is($resolver_results[0]{module}, 'QBit::TWebInterface::Request',
    'recursive resolver failure remains attached to the selected target');
is($resolver_results[0]{status}, 'FAIL',
    'recursive resolver failure is a target failure');
is($resolver_results[0]{error}, 'Dependency resolution failed',
    'recursive resolver failure has a specific classification');

my ($resolver_fh, $resolver_path) = tempfile();
print {$resolver_fh} $resolver_output;
close $resolver_fh or die "cannot close $resolver_path: $!";
my @streamed_resolver_results = parse_all_module_results_from_file($resolver_path);
is(scalar @streamed_resolver_results, 1,
    'streaming parser creates a target result for recursive resolution failure');
is($streamed_resolver_results[0]{module}, 'QBit::TWebInterface::Request',
    'streaming parser attributes recursive resolver failure to selected target');
is($streamed_resolver_results[0]{error}, 'Dependency resolution failed',
    'streaming parser preserves the resolver failure classification');

{
    no warnings 'redefine';
    no warnings 'once';
    local *main::run_standard_perl_oracle = sub { return ('FAIL', 'oracle.log') };
    apply_standard_perl_oracle(\@resolver_results, 90);
}
is($resolver_results[0]{status}, 'PERL_FAIL',
    'matching standard Perl resolver failure becomes PERL_FAIL');
is($resolver_results[0]{perl_oracle_log}, 'oracle.log',
    'standard Perl resolver log is attached to the target result');

my $dependency_module = 'Perl-Critic-PolicyBundle-PERLANCAR';
my $dependency_dist = 'Perl-Critic-PolicyBundle-PERLANCAR-0.002';
my $plural_line = '3 dependencies missing (Perl::Critic::Policy,Perl::Critic::Utils,Perl::Critic::Utils::PPI); additionally test harness failed';
is_deeply(
    [failure_marker_from_log_line($plural_line, $dependency_module)],
    ['Dependency fail', $dependency_module,
        'Perl::Critic::Policy,Perl::Critic::Utils,Perl::Critic::Utils::PPI'],
    'plural missing-prerequisite summary retains parent and dependency names',
);

my $dependency_output = <<LOG;
Running test for module '$dependency_module'
Checksum for /tmp/cpan/sources/authors/id/P/PE/PERLANCAR/$dependency_dist.tar.gz ok
Running make test for P/PE/PERLANCAR/$dependency_dist.tar.gz
$plural_line
Result: FAIL
make test -- NOT OK
LOG
my @dependency_results = parse_all_module_results($dependency_output);
is($dependency_results[0]{module}, $dependency_module,
    'plural prerequisite failure is attached to the selected distribution');
is($dependency_results[0]{error},
    'Dependency fail: Perl::Critic::Policy,Perl::Critic::Utils,Perl::Critic::Utils::PPI',
    'in-memory parser preserves every missing prerequisite');
is(categorize_error($dependency_results[0]), 'Dependency fail',
    'plural prerequisite failure reaches the dependency failure category');

my ($dependency_fh, $dependency_path) = tempfile();
print {$dependency_fh} $dependency_output;
close $dependency_fh or die "cannot close $dependency_path: $!";
my @streamed_dependency_results = parse_all_module_results_from_file($dependency_path);
is($streamed_dependency_results[0]{module}, $dependency_module,
    'streaming parser attaches plural prerequisite failure to the selected distribution');
is($streamed_dependency_results[0]{error},
    'Dependency fail: Perl::Critic::Policy,Perl::Critic::Utils,Perl::Critic::Utils::PPI',
    'streaming parser preserves every missing prerequisite');

my $incomplete_oracle_output = <<'LOG';
Running test for module 'Perl-Critic-PolicyBundle-PERLANCAR'
Fetching PPI-1.297
HTTP response: 404 Not Found
Giving up on prerequisite PPI
LOG
my ($incomplete_fh, $incomplete_path) = tempfile();
print {$incomplete_fh} $incomplete_oracle_output;
close $incomplete_fh or die "cannot close $incomplete_path: $!";
my @incomplete_oracle_results = parse_all_module_results_from_file($incomplete_path);
is(scalar @incomplete_oracle_results, 0,
    'an oracle that only failed while installing a prerequisite remains unavailable');

{
    no warnings 'redefine';
    no warnings 'once';
    local *main::run_standard_perl_oracle = sub { return ('UNAVAILABLE', 'oracle-incomplete.log') };
    apply_standard_perl_oracle(\@dependency_results, 90);
}
is($dependency_results[0]{status}, 'FAIL',
    'unavailable standard Perl prerequisite download does not become PERL_FAIL');
is($dependency_results[0]{perl_oracle_log}, 'oracle-incomplete.log',
    'unavailable oracle log remains attached for investigation');

my $unarchive_output = <<'LOG';
Running test for module 'DR::TarantoolQueue'
Checksum for /tmp/cpan/sources/authors/id/U/UN/UNERA/DR-TarantoolQueue-0.44.tar.gz ok
DR-TarantoolQueue-0.44/MANIFEST: Can't replace existing directory with non-directory: Directory not empty
tar: Error exit delayed from previous errors.
Couldn't untar DR-TarantoolQueue-0.44.tar: child exited with value 1
  UNERA/DR-TarantoolQueue-0.44.tar.gz
  Had problems unarchiving. Please build manually
LOG
my @unarchive_results = parse_all_module_results($unarchive_output);
is(scalar @unarchive_results, 1,
    'CPAN unarchive failure creates a target result');
is($unarchive_results[0]{module}, 'DR::TarantoolQueue',
    'unarchive failure remains attached to the selected target');
is($unarchive_results[0]{status}, 'FAIL',
    'unarchive failure is a target failure');
is($unarchive_results[0]{error}, 'Unarchive failed',
    'unarchive failure has a specific classification');

my ($unarchive_fh, $unarchive_path) = tempfile();
print {$unarchive_fh} $unarchive_output;
close $unarchive_fh or die "cannot close $unarchive_path: $!";
my @streamed_unarchive_results = parse_all_module_results_from_file($unarchive_path);
is(scalar @streamed_unarchive_results, 1,
    'streaming parser creates a target result for unarchive failure');
is($streamed_unarchive_results[0]{module}, 'DR::TarantoolQueue',
    'streaming parser attributes unarchive failure to selected target');
is($streamed_unarchive_results[0]{error}, 'Unarchive failed',
    'streaming parser preserves the unarchive failure classification');

{
    no warnings 'redefine';
    no warnings 'once';
    local *main::run_standard_perl_oracle = sub { return ('FAIL', 'oracle-unarchive.log') };
    apply_standard_perl_oracle(\@unarchive_results, 90);
}
is($unarchive_results[0]{status}, 'PERL_FAIL',
    'matching standard Perl unarchive failure becomes PERL_FAIL');
is($unarchive_results[0]{perl_oracle_log}, 'oracle-unarchive.log',
    'standard Perl unarchive log is attached to the target result');

done_testing;
