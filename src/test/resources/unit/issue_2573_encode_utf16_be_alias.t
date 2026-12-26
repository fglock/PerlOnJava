use strict;
use warnings;
use Test::More;
use Encode qw(encode find_encoding);

is(find_encoding('UTF16-BE')->name, 'UTF-16BE',
    'UTF16-BE resolves to the big-endian encoding');
is(unpack('H*', encode('UTF16-BE', "A\x{263A}")), '0041263a',
    'UTF16-BE emits big-endian bytes');

done_testing;
