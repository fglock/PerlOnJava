use strict;
use warnings;
use Test::More;

my @range = ('0.0');
my @indexes = $range[0] < $range[-1]
    ? $range[0] .. $range[-1]
    : reverse $range[-1] .. $range[0];
is_deeply(\@indexes, [0], 'integral decimal range endpoint produces an integer');

done_testing;
