use strict;
use warnings;
use Config;
use Cwd qw(getcwd);
use File::Path qw(make_path remove_tree);
use File::Spec;
use File::Temp qw(tempdir);
use Test::More;

my $original_dir = getcwd();
my $root = tempdir(CLEANUP => 0);
END {
    chdir $original_dir if defined $original_dir;
    remove_tree($root) if defined $root && -d $root;
}

my $dist = File::Spec->catdir($root, 'NoTestsDist');
make_path(File::Spec->catdir($dist, 'lib', 'Local'));

open my $pm_fh, '>', File::Spec->catfile($dist, 'lib', 'Local', 'NoTests.pm')
    or die "create module: $!";
print {$pm_fh} "package Local::NoTests; our \$VERSION = '0.01'; 1;\n";
close $pm_fh or die "close module: $!";

open my $makefile_pl, '>', File::Spec->catfile($dist, 'Makefile.PL')
    or die "create Makefile.PL: $!";
print {$makefile_pl} <<'EOF';
use strict;
use warnings;
use ExtUtils::MakeMaker;

WriteMakefile(
    NAME         => 'Local::NoTests',
    VERSION_FROM => 'lib/Local/NoTests.pm',
);
EOF
close $makefile_pl or die "close Makefile.PL: $!";

use ExtUtils::MakeMaker;

chdir $dist or die "chdir $dist: $!";

WriteMakefile(
    NAME         => 'Local::NoTests',
    VERSION_FROM => 'lib/Local/NoTests.pm',
);
ok(-f 'Makefile', 'WriteMakefile generates Makefile for distribution without tests');

my $make = $Config{make} || 'make';
open my $test_fh, '-|', $make, 'test'
    or die "run $make test: $!";
my $test_out = do { local $/; <$test_fh> };
close $test_fh;
my $test_status = $?;
is($test_status, 0, 'make test exits 0 when no tests are defined')
    or diag($test_out);

like(
    $test_out,
    qr/No tests defined for Local::NoTests extension\./,
    'make test emits standard ExtUtils::MakeMaker no-tests message'
);

done_testing();
