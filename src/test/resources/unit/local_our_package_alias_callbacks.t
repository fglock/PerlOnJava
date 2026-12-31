use strict;
use warnings;
use Test::More;

package LocalAlias;
our ($value, @list, %hash) = (7);
@list = (8);
%hash = (nine => 9);
sub values { return ($value, $list[0], $hash{nine}) }

package main;
my @seen;
sub exercise {
    my ($setup, $observe) = @_;
    local $value = 0;
    local @list;
    local (%hash) = (nine => 3);
    $setup->();
    push @seen, [$observe->()];
}

exercise(
    sub { $value = 1; @LocalAlias::list = (2) },
    sub { LocalAlias::values() },
);
exercise(sub { }, sub { LocalAlias::values() });

is_deeply(\@seen, [[1, 2, 3], [0, undef, 3]],
    'local resolves package aliases in callbacks after a package change');
is_deeply([LocalAlias::values()], [7, 8, 9], 'original package slots are restored');
done_testing;
