use strict;
use warnings;
use Test::More;
use Config;
use Cwd qw(getcwd);
use File::Path qw(make_path);
use File::Temp qw(tempdir);
use ExtUtils::MakeMaker;

my $orig_dir = getcwd();
my $tmpdir = tempdir(CLEANUP => 1);

END {
    chdir $orig_dir if defined $orig_dir;
}

chdir $tmpdir or die "chdir $tmpdir: $!";
make_path('lib/Local') or die "make_path lib/Local: $!";

open my $pm, '>', 'lib/Local/AutoDir.pm'
    or die "create test module: $!";
print {$pm} "package Local::AutoDir;\nour \$VERSION = '0.01';\n1;\n";
close $pm or die "close test module: $!";

open my $mpl, '>', 'Makefile.PL'
    or die "create Makefile.PL: $!";
print {$mpl} "use ExtUtils::MakeMaker;\nWriteMakefile(NAME => 'Local::AutoDir', VERSION => '0.01');\n";
close $mpl or die "close Makefile.PL: $!";

WriteMakefile(
    NAME    => 'Local::AutoDir',
    VERSION => '0.01',
);

my $make = $Config{make} || 'make';
my $rc = system($make);
is($rc, 0, 'make succeeds');
ok(-d 'blib/lib/auto/Local/AutoDir', 'make creates blib/lib/auto/<FULLEXT>');
ok(-d 'blib/arch/auto/Local/AutoDir', 'make creates blib/arch/auto/<FULLEXT>');

done_testing();
