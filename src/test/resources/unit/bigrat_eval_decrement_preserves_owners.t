use strict;
use warnings;
use Math::BigRat;
use Test::More tests => 2;

our ($try, $x, $got);

$try = '$x = Math::BigRat->new("15/6"); --$x;';
$got = eval $try;
is($got, '3/2', $try);

$try = '$x = Math::BigRat->new("-3/2"); --$x;';
$got = eval $try;
is($got, '-5/2', $try);
