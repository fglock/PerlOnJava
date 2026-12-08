use strict;
use warnings;
use Test::More;

LABEL: while (1) {
    last(LABEL);
}

pass('parenthesized bareword loop label is accepted under strict subs');
done_testing;
