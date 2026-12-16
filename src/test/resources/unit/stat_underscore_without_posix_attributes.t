use strict;
use warnings;
use File::Temp qw(tempfile);
use Test::More tests => 6;

my ($file, $path) = tempfile();
print {$file} "cached stat fallback\n" or die "write $path: $!";
close $file or die "close $path: $!";

ok(-e $path, 'file test caches the file metadata');
my @stat = stat _;
is(scalar @stat, 13, 'stat underscore returns the cached stat record');
is($stat[7], length("cached stat fallback\n"),
    'the cached stat record retains the file size');

ok(!(-u _), '-u underscore is false when special mode bits are absent');
ok(!(-g _), '-g underscore is false when special mode bits are absent');
ok(!(-k _), '-k underscore is false when special mode bits are absent');
