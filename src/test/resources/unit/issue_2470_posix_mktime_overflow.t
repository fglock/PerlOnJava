use strict;
use warnings;
use POSIX qw(mktime);
use Test::More;

is(
    mktime(0, 0, 5, 30, 1, 102, 0, 0, -1),
    mktime(0, 0, 5, 2, 2, 102, 0, 0, -1),
    'day overflow normalizes into the following month',
);
is(
    mktime(0, 0, 5, 1, 12, 101, 0, 0, -1),
    mktime(0, 0, 5, 1, 0, 102, 0, 0, -1),
    'month overflow normalizes into the following year',
);

done_testing();
