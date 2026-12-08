use strict;
use warnings;
use Test::More;

my %hash = map { $_ => 1 } qw(a b c d e f g);
my $count = scalar(keys %hash);
my $result = 2 * scalar(keys %hash) + 2;

is($count, 7, 'scalar keys count is unchanged');
is(scalar(2 + 3), 5, 'arithmetic inside scalar parentheses remains part of its operand');
is($result, 16, 'arithmetic after scalar(...) remains outside its parentheses');

done_testing;
