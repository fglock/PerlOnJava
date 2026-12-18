use strict;
use warnings;
use Test::More;

my @values = (1, 2, 3);
is_deeply(\@values, [1, 2, 3], 'plain values initialize the array');

push @values, 4, 5;
is_deeply(\@values, [1, 2, 3, 4, 5],
    'push stores each plain value in its own array slot');

my $first = \$values[0];
$$first = 9;
is($values[0], 9, 'a reference to a pushed array cell remains writable');

my $array = \@values;
push @$array, 6;
is_deeply(\@values, [9, 2, 3, 4, 5, 6],
    'push through an array reference updates the same array');

done_testing();
