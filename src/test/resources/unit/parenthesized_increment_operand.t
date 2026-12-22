use strict;
use warnings;
use Test::More;

# The parentheses around an increment operand do not change the modified scalar.
my %h = (c => 1);
my @a = (5);
my $s = 7;
my $pre = ++($h{c});
is($pre, 2, 'pre-increment of a parenthesized hash element returns the new value');
is($h{c}, 2, 'hash element incremented');
is(--($h{c}), 1, 'pre-decrement of a parenthesized hash element');
is(++($a[0]), 6, 'pre-increment of a parenthesized array element');
is(($s)++, 7, 'post-increment of a parenthesized scalar returns the old value');
is($s, 8, 'scalar incremented');
my $ref = { n => 10 };
my $count = ++($ref->{n});
is($count, 11, 'pre-increment through a reference inside a sub');
sub bump { my ($self) = @_; my $c = ++($self->{n}); return $c }
is(bump($ref), 12, 'pre-increment of a parenthesized element in a sub body');

done_testing;
