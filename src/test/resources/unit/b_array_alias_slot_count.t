use strict;
use warnings;
use B ();
use feature 'refaliasing';
no warnings 'experimental::refaliasing';
use Scalar::Util qw(refaddr weaken);
use Test::More;

my @values = (1, 0, 1);
my $before = B::svref_2object(\$values[0])->REFCNT;
\$values[2] = \$values[0];
is(refaddr(\$values[0]), refaddr(\$values[2]), 'both array indices point to the same scalar cell');
is(B::svref_2object(\$values[0])->REFCNT, $before + 1, 'a second slot in the same array adds one scalar owner');
\$values[3] = \$values[0];
is(B::svref_2object(\$values[0])->REFCNT, $before + 2, 'each additional alias in the same array adds its own slot count');
pop @values;
is(B::svref_2object(\$values[0])->REFCNT, $before + 1, 'a pop removes only its own slot count');
$values[2] = 123;
is($values[0], 123, 'writing through the alias updates the original cell');
my $discard = pop @values;
is(B::svref_2object(\$values[0])->REFCNT, $before, 'removing one alias removes exactly one scalar owner');

my @shifted = ('a0' .. 'a9');
my $element_count = B::svref_2object(\$shifted[2])->REFCNT;
unshift @shifted, \\$shifted[2];
is(refaddr(${ $shifted[0] }), refaddr(\$shifted[3]), 'unshift preserves an existing reference to the moved element');
is(B::svref_2object(\$shifted[3])->REFCNT, $element_count + 1, 'the nested reference adds one owner to the moved scalar');

our @destroyed;
{
    package ArrayAliasScalarOwner;
    sub DESTROY { push @main::destroyed, ${$_[0]} }
}
my @owned;
{
    my $label = 'owned';
    $owned[0] = bless \$label, 'ArrayAliasScalarOwner';
}
my $weak_cell = \$owned[0];
weaken($weak_cell);
\$owned[1] = \$owned[0];
is(B::svref_2object($weak_cell)->REFCNT, 2, 'a weak observer does not enter the alias storage count');
delete $owned[0];
ok(defined $weak_cell, 'the remaining alias keeps the original cell alive');
is_deeply(\@destroyed, [], 'removing one alias does not destroy its value');
delete $owned[1];
ok(!defined $weak_cell, 'removing the final alias releases the cell');
is_deeply(\@destroyed, ['owned'], 'the final alias releases its value exactly once');

done_testing;
