use strict;
use warnings;
use Test::More;

sub make_closures {
    my @closures;
    for my $i (0 .. 15) {
        my $value = $i;
        push @closures, sub { ++$value };
    }
    return @closures[7, 0, 7, 15, 2];
}

my @result = make_closures();
is_deeply([map { $_->() } @result], [8, 1, 9, 16, 3],
    'returned closures retain their own cells in traversal order');
is($result[0]->(), 10, 'duplicate returned closure shares its captured cell');
is($result[1]->(), 2, 'other returned closure retains its own state');
done_testing();
