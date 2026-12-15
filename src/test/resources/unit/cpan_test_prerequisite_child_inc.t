use strict;
use warnings;
use Config;
use Cwd qw(getcwd);
use File::Path qw(make_path remove_tree);
use File::Spec;
use File::Temp qw(tempdir);
use Test::More;
use Text::ParseWords ();

plan skip_all => 'requires PerlOnJava CPAN test command setup'
    unless $Config{archname} =~ /^java-/;

require ExtUtils::MakeMaker;
ExtUtils::MakeMaker->import;

my $original_dir = getcwd();
my $root = tempdir(CLEANUP => 0);
END {
    chdir $original_dir if defined $original_dir;
    remove_tree($root) if defined $root && -d $root;
}

my $target = File::Spec->catdir($root, 'Target');
my $dependency_lib = File::Spec->catdir($root, 'Prerequisite', 'blib', 'lib');
make_path(
    File::Spec->catdir($target, 'blib'),
    File::Spec->catdir($target, 'lib', 'Local'),
    File::Spec->catdir($target, 't'),
    File::Spec->catdir($dependency_lib, 'Local'),
);

open my $target_module, '>', File::Spec->catfile($target, 'lib', 'Local', 'Target.pm')
    or die "create target module: $!";
print {$target_module} "package Local::Target; our \$VERSION = '0.01'; 1;\n";
close $target_module or die "close target module: $!";

open my $dependency_module, '>', File::Spec->catfile($dependency_lib, 'Local', 'BuiltPrerequisite.pm')
    or die "create prerequisite module: $!";
print {$dependency_module} "package Local::BuiltPrerequisite; 1;\n";
close $dependency_module or die "close prerequisite module: $!";

open my $makefile_marker, '>', File::Spec->catfile($target, 'Makefile.PL')
    or die "create Makefile.PL marker: $!";
close $makefile_marker or die "close Makefile.PL marker: $!";

open my $child_test, '>', File::Spec->catfile($target, 't', '00-prerequisite.t')
    or die "create child test: $!";
print {$child_test} <<'CHILD_TEST';
use strict;
use warnings;
use Test::More tests => 2;
my $loaded = eval { require Local::BuiltPrerequisite; 1 };
ok($loaded, 'built prerequisite loads in the test child')
    or diag("child \@INC: @INC; load error: $@");
ok(grep { $_ eq $ENV{PERLONJAVA_EXPECTED_PREREQUISITE} } @INC,
   'built prerequisite path reaches the test child \@INC');
CHILD_TEST
close $child_test or die "close child test: $!";

chdir $target or die "chdir $target: $!";
local $ENV{PERL5LIB} = '';
local $ENV{HARNESS_PERL_SWITCHES} = '-T';
local $ENV{PERLONJAVA_EXPECTED_PREREQUISITE} = $dependency_lib;

WriteMakefile(
    NAME         => 'Local::Target',
    VERSION_FROM => 'lib/Local/Target.pm',
);

open my $manifest, '>', File::Spec->catfile('blib', '.perlonjava-cpan-perl5lib')
    or die "create CPAN prerequisite manifest: $!";
print {$manifest} $dependency_lib;
close $manifest or die "close CPAN prerequisite manifest: $!";

my $output_file = File::Spec->catfile($root, 'make-test.log');
my @make = Text::ParseWords::shellwords($Config{make} || 'make');
my $make_status;
{
    open local *STDOUT, '>', $output_file or die "create make output log: $!";
    open local *STDERR, '>&STDOUT' or die "redirect make stderr: $!";
    $make_status = system('timeout', '120', @make, 'test');
}

open my $output_fh, '<', $output_file or die "open make output log: $!";
my $output = do { local $/; <$output_fh> };
close $output_fh or die "close make output log: $!";

diag($output) unless $make_status == 0;
is($make_status, 0,
    'generated MakeMaker test command exposes the built prerequisite to its child');
like($output, qr/All tests successful/,
    'taint-mode Test::Harness child completed its prerequisite checks');
like($output, qr/Files=1,\s+Tests=2/,
    'Test::Harness ran both child assertions');

done_testing();
