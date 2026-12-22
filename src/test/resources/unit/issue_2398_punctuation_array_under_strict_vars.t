use strict;
use warnings;
use Test::More;

@! = qw(first second);
is_deeply(\@!, [qw(first second)], '\@! is a punctuation array under strict vars');

done_testing();
