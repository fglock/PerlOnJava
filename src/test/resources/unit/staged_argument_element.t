use strict;
use warnings;
use Test::More;

sub literal { $_[0] }
sub variable { my $index = 1; $_[$index] }
sub negative { $_[-1] }
sub nested { $_[$_[1]] }
sub assign { $_[0] = 'changed'; return $_[0] }
sub missing { $_[3] = 'created'; return join ',', @_ }
sub subscript_changes_args { $_[do { push @_, 'new'; -1 }] }

my ($first, $second) = ('one', 'two');
is(literal($first, $second), 'one', 'literal index reads caller value');
is(variable($first, $second), 'two', 'dynamic index reads caller value');
is(negative($first, $second), 'two', 'negative index is relative to the argument count');
is(nested('zero', 0), 'zero', 'nested argument access preserves the outer frame');
is(assign($first), 'changed', 'argument element remains assignable');
is($first, 'changed', 'assignment updates the caller cell');
is(missing('a'), 'a,,,created', 'missing lvalue materializes the argument array');
is(subscript_changes_args('old'), 'new', 'subscript side effects precede the array access');

done_testing();
