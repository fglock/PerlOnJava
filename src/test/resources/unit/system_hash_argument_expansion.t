use strict;
use warnings;
use Test::More tests => 1;

if ($^O eq 'MSWin32') {
    plan skip_all => 'POSIX shell argument counting is unavailable';
}

my %arguments = (alpha => 1, beta => 2);
my $status = system('/bin/sh', '-c', '[ "$#" -eq 4 ]', 'sh', %arguments);
is($status, 0, 'hash expands to four key/value child arguments');
