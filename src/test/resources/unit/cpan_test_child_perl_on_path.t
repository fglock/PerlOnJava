use strict;
use warnings;
use Config;
use File::Temp qw(tempdir);
use CPAN::Distribution;
use Test::More;

plan skip_all => 'requires PerlOnJava without fork'
    if $Config::Config{d_fork} || $^O eq 'MSWin32';

my $build_dir = tempdir(CLEANUP => 1);
my $script = "$build_dir/cli-script";
open my $script_fh, '>', $script or die "open $script: $!";
print {$script_fh} <<'SCRIPT';
#!/usr/bin/env perl
use Config;
print "$Config{archname}\n";
SCRIPT
close $script_fh or die "close $script: $!";
chmod 0755, $script or die "chmod $script: $!";

my $parent_path = $ENV{PATH};
my $quoted_script = $script;
$quoted_script =~ s/'/'\\''/g;
my ($tests_ok, $output) = CPAN::Distribution::_perlonjava_capture_test_command(
    "'$quoted_script'", undef, $build_dir,
);
ok($tests_ok, 'captured test command exits successfully');
is($output, "$Config::Config{archname}\n",
    'env perl starts the same PerlOnJava runtime as the test process');
is($ENV{PATH}, $parent_path, 'test command restores the parent PATH');
ok(-x "$build_dir/blib/.perlonjava-bin/perl",
    'test command creates a local PerlOnJava executable');

done_testing();
