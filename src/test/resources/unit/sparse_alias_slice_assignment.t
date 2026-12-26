use strict;
use warnings;
use Test::More;

my @source = (11, 22, 33, 44, 55, 66, 77, 88, 99);
my $subset = sub { \@_ }->(@source[2 .. 5, 7, 9, 11]);

is(scalar @source, 12, 'passing the sparse slice extends the source array');
is_deeply(\@source, [11, 22, 33, 44, 55, 66, 77, 88, 99, undef, undef, undef],
    'sparse call arguments preserve source holes');

$$subset[1] = 42;
$$subset[-1] = 123;
is_deeply(\@source, [11, 22, 33, 42, 55, 66, 77, 88, 99, undef, undef, 123],
    'negative index selects the final sparse source alias');
@$subset[5, 3] = (456);
is_deeply($subset, [33, 42, 55, undef, 88, 456, 123],
    'short slice assignment clears unmatched aliased arguments');
is_deeply(\@source, [11, 22, 33, 42, 55, undef, 77, 88, 99, 456, undef, 123],
    'slice assignment writes the selected source aliases');

done_testing();
