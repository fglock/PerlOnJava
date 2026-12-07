use strict;
use warnings;
use Test::More;

my $compiled = eval q{
    use feature 'keyword_all', 'keyword_any';
    no warnings 'experimental::keyword_all', 'experimental::keyword_any';
    sub all_positive { all { $_ > 0 } @_ }
    sub any_above_two { any( { $_ > 2 } @_ ) }
    1;
};

SKIP: {
    skip 'keyword_all and keyword_any are unavailable in this system Perl', 4
        unless $compiled;
    ok(all_positive(1, 2, 3), 'all accepts a literal block and a list');
    ok(!all_positive(1, 0, 3), 'all stops when a predicate is false');
    ok(any_above_two(1, 3), 'any accepts a literal block in parentheses');
    ok(!any_above_two(1, 2), 'any returns false when no item matches');
}

done_testing();
