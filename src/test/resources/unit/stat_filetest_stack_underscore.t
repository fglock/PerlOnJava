use strict;
use warnings;
use File::Temp qw(tempfile);
use Test::More tests => 2;

my ($fh, $path) = tempfile();
print {$fh} 'x';
close $fh or die "close: $!";

is(-s $path, 1, 'populate stat cache with a one-byte regular file');
is(-s -r -f _, 1, 'stacked file tests use the cached stat handle');

unlink $path or die "unlink: $!";
