use strict;
use warnings;
use Test::More;

if ($^O eq 'MSWin32') {
    plan skip_all => 'POSIX shell argument counting is unavailable';
}
plan tests => 1;

my %arguments = (alpha => 1, beta => 2);
my $status = system('/bin/sh', '-c', '[ "$#" -eq 4 ]', 'sh', %arguments);
is($status, 0, 'hash expands to four key/value child arguments');
