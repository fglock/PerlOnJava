use strict;
use warnings;
use Config;
use Cwd qw(getcwd);
use ExtUtils::MakeMaker;
use File::Path qw(make_path);
use File::Temp qw(tempdir);
use Test::More;

plan skip_all => 'requires Unix-style make recipes' if $^O eq 'MSWin32';

my $original_dir = getcwd();
my $temp = tempdir(CLEANUP => 1);
END { chdir $original_dir if defined $original_dir; }
chdir $temp or die "chdir $temp: $!";
make_path('lib/Fixture', 'extra', 't');

sub put_file {
    my ($path, $content) = @_;
    open my $fh, '>', $path or die "open $path: $!";
    print {$fh} $content or die "write $path: $!";
    close $fh or die "close $path: $!";
}

put_file('Makefile.PL', "use ExtUtils::MakeMaker;\n");
put_file('lib/Fixture/HarnessProbe.pm', "package Fixture::HarnessProbe; 1;\n");
put_file('extra/ProbeOption.pm', <<'OPTION_MODULE');
package ProbeOption;
sub import { $ENV{HARNESS_PROBE_OPTION} = 'loaded' }
1;
OPTION_MODULE
put_file('t/smoke.t', <<'TEST_SCRIPT');
use Test::More tests => 1;
use Fixture::HarnessProbe;
is($ENV{HARNESS_PROBE_OPTION}, 'loaded', 'test recipe loaded the extra module');
TEST_SCRIPT

# A postamble extension can capture the inherited hook before WriteMakefile
# and add options to the harness command it returns.
my $original_harness = MY->can('test_via_harness');
ok($original_harness, 'MY inherits the test harness command generator');
my $custom_harness = sub {
    return '' unless $original_harness;
    my $command = $original_harness->(@_);
    $command =~ s/("-MExtUtils::Command::MM")/"-Iextra" "-MProbeOption" $1/;
    return $command;
};
my $recipe = $custom_harness->('MY', '$(FULLPERLRUN)', 't/smoke.t');
{
    no warnings 'once';
    local *MY::test_via_harness = $custom_harness;
    local *MY::postamble = sub {
        return "check_probe :: probe\n\nprobe :: pure_all\n$recipe";
    };
    WriteMakefile(NAME => 'Fixture::HarnessProbe', VERSION => '0.001');
}

open my $fh, '<', 'Makefile' or die "open Makefile: $!";
my $makefile = do { local $/; <$fh> };
close $fh or die "close Makefile: $!";
like($makefile, qr/^check_probe\s*::\s*probe$/m, 'postamble keeps the alias');
like($makefile, qr/^probe\s*::\s*pure_all\n\t[^\n]*"-Iextra" "-MProbeOption"[^\n]*t\/smoke\.t/m,
    'custom test target keeps the harness recipe and injected options');
is(system(($ENV{MAKE} || $Config{make} || 'make'), 'check_probe'), 0,
    'the alias runs the custom test harness');
is(system(($ENV{MAKE} || $Config{make} || 'make'), 'test'), 0,
    'the default test target uses the overridden harness hook');

done_testing();
