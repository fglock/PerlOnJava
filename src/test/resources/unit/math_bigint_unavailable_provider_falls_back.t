use strict;
use warnings;
use Test::More;
use Math::BigInt lib => 'GMP';

my $number = Math::BigInt->new('123456789012345678901234567890');
is("$number", '123456789012345678901234567890',
    'Math::BigInt falls back when an optional provider cannot load');

done_testing;
