use strict;
use warnings;
use Test::More;
use Scalar::Util qw(dualvar);

# List assignment to an array from plain (non-reference) scalar values must
# copy each value, keep earlier element references pointing at the old
# elements, and return the right count and list.

{
    my @a = (1, 2, 3);
    is("@a", "1 2 3", 'literal list');
    my $n = (@a = (4, 5));
    is($n, 2, 'assignment in scalar context returns the right-hand count');
    is("@a", "4 5", 'shorter list replaces all elements');
    my @r = (@a = ('x', 'y', 'z'));
    is("@r", "x y z", 'assignment in list context returns the new elements');
}

{
    my ($x, $y) = (10, 20);
    my @a = ($x, $y);
    $x = 11;
    $a[1] = 21;
    is("$x $y @a", "11 20 10 21", 'elements are copies of the source scalars');
}

{
    my @a = (1, 2, 3);
    @a = ($a[2], $a[1], $a[0]);
    is("@a", "3 2 1", 'elements of the same array are read before replacement');
    @a = (@a, 4);
    is("@a", "3 2 1 4", 'the array itself on the right-hand side');
}

{
    my @a = (1, 2);
    my $ref = \$a[0];
    @a = (7, 8);
    is($$ref, 1, 'reference to a replaced element keeps the old value');
    $$ref = 99;
    is("@a", "7 8", 'writing through the old reference does not touch the array');
}

{
    my @a = (1, 2, 3);
    for my $e (@a) {
        @a = (4, 5, 6) if $e == 1;
    }
    is("@a", "4 5 6", 'assignment while iterating the array');
}

{
    my @a = (undef, '', 0, '0.0', 'str', 3.5, -2, 18446744073709551615);
    is(scalar(@a), 8, 'mixed plain values');
    ok(!defined $a[0], 'undef element');
    is($a[3], '0.0', 'string that looks like a number keeps its text');
    is($a[7], 18446744073709551615, 'unsigned value');
    my $d = dualvar(5, 'five');
    my @b = ($d);
    is($b[0] + 0, 5, 'dualvar numeric part is copied');
    is("$b[0]", 'five', 'dualvar string part is copied');
}

{
    our @g;
    @g = (1, 2);
    sub reset_g { local @g = (8, 9); return "@g" }
    is(reset_g(), "8 9", 'assignment to a localized package array');
    is("@g", "1 2", 'package array restored after local');
}

{
    my @a;
    sub fill { my @in = (1, 2, 3); return @in }
    @a = fill() for 1 .. 3;
    is("@a", "1 2 3", 'repeated assignment from a sub returning a lexical array');
}

{
    my @a = (1);
    my $ok = eval { (@a = (1, 2)) = (3); 1 };
    ok($ok, 'assignment result is an lvalue list');
}

{
    my @a = map { $_ * 2 } 1 .. 3;
    @a = (1, 2, 3) for 1 .. 2;
    push @a, 4;
    is(scalar(@a), 4, 'push after repeated plain assignment');
}

{
    my @a = (1, 2);
    my $x = 5;
    is(push(@a, $x, 6), 4, 'push returns the new element count');
    $x = 50;
    is("@a", "1 2 5 6", 'pushed elements are copies');
    push @a, $a[0];
    $a[0] = 100;
    is("@a", "100 2 5 6 1", 'pushing an element of the same array copies it');
    my $ref = \$a[1];
    push @a, 7;
    $$ref = 20;
    is($a[1], 20, 'element references survive a push');
}

{
    sub push_args { push @_, 3; return scalar(@_) . ":@_" }
    my ($p, $q) = (1, 2);
    is(push_args($p, $q), '3:1 2 3', 'push onto @_ that aliases caller variables');
    is("$p $q", '1 2', 'caller variables unchanged by push onto @_');
    sub push_and_modify { push @_, 9; $_[0] = 'changed'; return }
    push_and_modify($p);
    is($p, 'changed', '@_ still aliases the caller after a push');
}

{
    my @a = (1);
    my $count = 0;
    for my $e (@a) { push @a, $e + 1 if $e < 3; $count++ }
    is("@a", "1 2 3", 'push while iterating extends the loop');
    is($count, 3, 'loop visits pushed elements');
}

done_testing();
