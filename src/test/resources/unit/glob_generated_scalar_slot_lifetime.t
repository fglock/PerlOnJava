use strict;
use warnings;
use Scalar::Util qw(refaddr weaken);
use Symbol qw(gensym);
use Test::More;

our @destroyed;
{
    package GlobScalarSlotMarker;
    sub DESTROY { push @main::destroyed, ${$_[0]} }
}

my $glob = gensym;
my $first_weak;
{
    my $label = 'first';
    my $first = bless \$label, 'GlobScalarSlotMarker';
    $first_weak = $first;
    weaken($first_weak);
    *$glob = \$first;
    is(refaddr(*$glob{SCALAR}), refaddr(\$first), 'generated glob aliases the original scalar');
}
ok(defined $first_weak, 'generated glob owns the scalar after lexical scope exits');
is_deeply(\@destroyed, [], 'the aliased value survives lexical scope exit');
my $replacement;
*$glob = \$replacement;
ok(!defined $first_weak, 'replacing the scalar slot releases the old alias');
is_deeply(\@destroyed, ['first'], 'old aliased value is destroyed at replacement');

my $last_weak;
{
    my $label = 'last';
    my $last = bless \$label, 'GlobScalarSlotMarker';
    $last_weak = $last;
    weaken($last_weak);
    *$glob = \$last;
}
ok(defined $last_weak, 'new alias keeps its value alive');
undef $glob;
ok(!defined $last_weak, 'final glob release drops the scalar alias');
is_deeply(\@destroyed, [qw(first last)], 'each value is destroyed exactly once in ownership order');
done_testing;
