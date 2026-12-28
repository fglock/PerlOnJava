use strict;
use warnings;
use Test::More;

is(unpack('H*', pack('N', ~4294959104)), '00001fff',
    'network integer packing preserves the low bits of an unsigned complement');

done_testing;
