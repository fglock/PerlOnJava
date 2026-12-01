use strict;
use warnings;
use feature 'switch';
use Test::More;

sub returns_zero () { 0 }

my $matched = 0;
given (0) {
    when (returns_zero()) { $matched = 1 }
}
is($matched, 1, 'falsey direct call result is smartmatched against the topic');

done_testing;
