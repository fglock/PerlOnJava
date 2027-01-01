use strict;
use warnings;
use Test::More;

# 1. Rvalue scalar dereference of missing array/hash slots under no strict 'refs'
{
    no strict 'refs';

    my @a;
    my $v1 = ${$a[2]};
    ok(!defined($v1), 'rvalue ${$a[2]} returns undef');
    ok(!defined($a[2]), 'rvalue ${$a[2]} does not vivify $a[2]');
    is(scalar(@a), 0, 'rvalue ${$a[2]} leaves @a empty');

    my %h;
    my $v2 = ${$h{hh}};
    ok(!defined($v2), 'rvalue ${$h{hh}} returns undef');
    ok(!exists($h{hh}), 'rvalue ${$h{hh}} does not create $h{hh}');

    my %nested;
    my $v3 = ${$nested{gg}{hh}};
    ok(!defined($v3), 'rvalue ${$nested{gg}{hh}} returns undef');
    is(ref($nested{gg}), 'HASH', 'rvalue ${$nested{gg}{hh}} vivifies intermediate hash');
    ok(!exists($nested{gg}{hh}), 'rvalue ${$nested{gg}{hh}} does not create leaf $nested{gg}{hh}');
}

# 2. Lvalue scalar dereference of missing array/hash slots under no strict 'refs'
{
    no strict 'refs';

    my @a;
    ${$a[2]} = 42;
    is(ref($a[2]), 'SCALAR', 'lvalue ${$a[2]} = 42 vivifies $a[2] to SCALAR ref');
    is(${$a[2]}, 42, 'lvalue ${$a[2]} = 42 stores 42');

    my %nested;
    ${$nested{gg}{hh}} = 99;
    is(ref($nested{gg}), 'HASH', 'lvalue ${$nested{gg}{hh}} = 99 vivifies intermediate hash');
    is(ref($nested{gg}{hh}), 'SCALAR', 'lvalue ${$nested{gg}{hh}} = 99 vivifies leaf SCALAR ref');
    is(${$nested{gg}{hh}}, 99, 'lvalue ${$nested{gg}{hh}} = 99 stores 99');
}

# 3. Non-strict $$a and $$$a in rvalue, lvalue, refgen, and subroutine argument context
{
    no strict 'refs';

    my $a;
    my $rval = $$a;
    ok(!defined($rval), 'nonstrict rvalue $$a on undef returns undef');
    ok(!defined($a), 'nonstrict rvalue $$a on undef leaves $a undef');

    my $set_arg = sub { $_[0] = 3 };
    my $inc_arg = sub { $_[0]++ };

    $set_arg->($$a);
    is(ref($a), 'SCALAR', 'nonstrict x($$a) vivifies $a to SCALAR ref');
    is($$a, 3, 'nonstrict x($$a) sets $$a to 3');

    $a = undef;
    $inc_arg->($$$a);
    is(ref($a), 'REF', 'nonstrict z($$$a) vivifies $a to REF');
    is(ref($$a), 'SCALAR', 'nonstrict z($$$a) vivifies $$a to SCALAR');
    is($$$a, 1, 'nonstrict z($$$a) increments $$$a to 1');

    my $b;
    $$b = 7;
    is(ref($b), 'SCALAR', 'nonstrict $$b = 7 vivifies $b to SCALAR ref');
    is($$b, 7, 'nonstrict $$b = 7 stores 7');
    is(++$$b, 8, 'nonstrict ++$$b increments to 8');

    my $c;
    my $rc = \$$c;
    is(ref($c), 'SCALAR', 'nonstrict \\$$c vivifies $c to SCALAR ref');
    $$rc = 11;
    is($$c, 11, 'nonstrict $$rc = 11 updates $$c');

    our $sym_target_2650 = 55;
    my $sym = 'sym_target_2650';
    is($$sym, 55, 'nonstrict symbolic scalar dereference still resolves');
}

# 4. Strict scalar dereference: rvalue dies without vivifying, lvalue autovivifies
{
    my $a;
    my $ok1 = eval { my $v = $$a; 1 };
    ok(!$ok1, 'strict rvalue $$a on undef dies');
    like($@, qr/Can't use an undefined value as a SCALAR reference/, 'strict rvalue $$a error message');
    ok(!defined($a), 'strict rvalue $$a leaves $a undef');

    my @arr;
    my $ok2 = eval { my $v = ${$arr[2]}; 1 };
    ok(!$ok2, 'strict rvalue ${$arr[2]} on missing slot dies');
    like($@, qr/Can't use an undefined value as a SCALAR reference/, 'strict rvalue ${$arr[2]} error message');
    ok(!defined($arr[2]), 'strict rvalue ${$arr[2]} does not vivify $arr[2]');

    my %h;
    my $ok3 = eval { my $v = ${$h{k}}; 1 };
    ok(!$ok3, 'strict rvalue ${$h{k}} on missing slot dies');
    like($@, qr/Can't use an undefined value as a SCALAR reference/, 'strict rvalue ${$h{k}} error message');
    ok(!exists($h{k}), 'strict rvalue ${$h{k}} does not create $h{k}');

    my $s1;
    $$s1 = 5;
    is(ref($s1), 'SCALAR', 'strict lvalue $$s1 = 5 autovivifies');
    is($$s1, 5, 'strict lvalue $$s1 = 5 stores 5');

    my $s2;
    is(++$$s2, 1, 'strict ++$$s2 autovivifies and increments');
    is(ref($s2), 'SCALAR', 'strict ++$$s2 leaves SCALAR ref');

    ${$arr[2]} = 6;
    is(ref($arr[2]), 'SCALAR', 'strict lvalue ${$arr[2]} = 6 autovivifies');
    is(${$arr[2]}, 6, 'strict lvalue ${$arr[2]} = 6 stores 6');

    ${$h{k}} = 7;
    is(ref($h{k}), 'SCALAR', 'strict lvalue ${$h{k}} = 7 autovivifies');
    is(${$h{k}}, 7, 'strict lvalue ${$h{k}} = 7 stores 7');
}

# 5. Tied scalar dereference in strict rvalue context calls FETCH exactly once
{
    package TiedScalarFetchCounter;
    sub TIESCALAR { my ($class, $val, $counter) = @_; bless [$val, $counter], $class }
    sub FETCH { ${$_[0][1]}++; $_[0][0] }
    package main;

    my $fetches = 0;
    tie my $tied_ref, 'TiedScalarFetchCounter', \42, \$fetches;
    my $val = $$tied_ref;
    is($val, 42, 'strict rvalue $$tied_ref dereferences fetched scalar ref');
    is($fetches, 1, 'strict rvalue $$tied_ref calls FETCH exactly once');

    $fetches = 0;
    tie my $tied_undef, 'TiedScalarFetchCounter', undef, \$fetches;
    my $ok = eval { my $v = $$tied_undef; 1 };
    ok(!$ok, 'strict rvalue $$tied_undef dies');
    like($@, qr/Can't use an undefined value as a SCALAR reference/, 'strict rvalue $$tied_undef error message');
    is($fetches, 1, 'strict rvalue $$tied_undef calls FETCH exactly once');
}

done_testing();
