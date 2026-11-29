use strict;
use warnings;
use Test::More;

our @a;
@a = qw(a b c);
{
    local(@a[4, 6]) = ('x', 'z');
    ok(!defined $a[3], 'localized sparse slice leaves the gap undefined');
    is($a[4], 'x', 'localized sparse slice has its first assigned value');
    is($a[6], 'z', 'localized sparse slice has its second assigned value');
}
is_deeply(\@a, [qw(a b c)], 'localized sparse slice restores the original array extent');

@a = qw(a b c);
{
    local(@a[4, 6]) = ('x', 'z');
    $a[5] = 'y';
    ok(!defined $a[3], 'localized slice preserves the undefined gap');
    is($a[4], 'x', 'first localized value survives an intervening write');
    is($a[5], 'y', 'write inside localized sparse extent is preserved');
    is($a[6], 'z', 'second localized value survives an intervening write');
}
is_deeply(\@a, ['a', 'b', 'c', undef, undef, 'y'],
    'localized slots are removed while an intervening write remains');

done_testing();
