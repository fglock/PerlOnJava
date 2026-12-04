use strict;
use warnings;
use Test::More;
use Math::BigRat;

our $x;
our $got;
my @cases = (
    ['$x = Math::BigRat->new("15/6"); --$x;', '3/2'],
    ['$x = Math::BigRat->new("-3/2"); --$x;', '-5/2'],
);

for my $case (@cases) {
    my ($source, $expected) = @$case;
    $got = eval $source;
    is($@, '', "eval succeeds: $source");
    is("$got", $expected, "result of $source") unless $@;
}

done_testing();
