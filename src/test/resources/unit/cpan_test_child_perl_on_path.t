use strict;
use warnings;
use Config;
use File::Temp qw(tempdir);
use CPAN::Distribution;
use Test::More;

plan skip_all => 'requires PerlOnJava without fork'
    if $Config::Config{d_fork} || $^O eq 'MSWin32';

my $build_dir = tempdir(CLEANUP => 1);
my $bin_dir = CPAN::Distribution::_perlonjava_test_perl_path($build_dir);
ok($bin_dir, 'created a local PerlOnJava executable directory');
my $perl = "$bin_dir/perl";
ok(-x $perl, 'local perl shim is executable');

my $script = "$build_dir/cli-script";
open my $script_fh, '>', $script or die "open $script: $!";
print {$script_fh} <<'SCRIPT';
#!/usr/bin/env perl
use Config;
print "$Config{archname}\n";
SCRIPT
close $script_fh or die "close $script: $!";
chmod 0755, $script or die "chmod $script: $!";

local $ENV{PATH} = join $Config::Config{path_sep},
    $bin_dir, (defined($ENV{PATH}) ? $ENV{PATH} : '');
open my $child, '-|', $script or die "run $script: $!";
my $archname = <$child>;
close $child;
is($?, 0, 'shebang child exits successfully');
is($archname, "$Config::Config{archname}\n",
    'env perl starts the same PerlOnJava runtime as the test process');

done_testing();
