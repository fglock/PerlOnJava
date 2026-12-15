use strict;
use warnings;
use Config;
use Cwd qw(getcwd);
use File::Temp qw(tempdir);
use Test::More;

my $original_dir = getcwd();
my $build_dir = tempdir(CLEANUP => 1);
END { chdir $original_dir if defined $original_dir }
chdir $build_dir or die "chdir $build_dir: $!";

open my $makefile_pl, '>', 'Makefile.PL'
    or die "create Makefile.PL marker: $!";
close $makefile_pl or die "close Makefile.PL marker: $!";

{
    package MY;
    sub postamble {
        return "\necho_probe:\n\t\$(NOECHO) \$(ECHO) ECHO_MACRO_OK > echo-probe.txt\n";
    }
}

use ExtUtils::MakeMaker;
WriteMakefile(NAME => 'Local::MakeMakerEcho', VERSION => '0.001');

open my $makefile_fh, '<', 'Makefile'
    or die "open generated Makefile: $!";
my $makefile = do { local $/; <$makefile_fh> };
close $makefile_fh or die "close generated Makefile: $!";

like($makefile, qr/^ECHO\s*=\s*echo\s*$/m,
    'generated Makefile defines the ECHO command macro');

my $make = $Config{make} || 'make';
is(system($make, 'echo_probe'), 0,
    'postamble target runs the ECHO macro successfully');

open my $output_fh, '<', 'echo-probe.txt'
    or die "open ECHO target output: $!";
my $output = do { local $/; <$output_fh> };
close $output_fh or die "close ECHO target output: $!";
like($output, qr/^ECHO_MACRO_OK\s*$/,
    'postamble target wrote the expected output');

chdir $original_dir or die "restore working directory: $!";
done_testing();
