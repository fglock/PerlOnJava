use strict;
use warnings;
use Test::More;

my @events;
my $live_temps = 0;

package Obj;
sub new {
    my ($class, $id) = @_;
    return bless { id => $id, x => 42 }, $class;
}
sub get_shift {
    my $self = shift;
    my $tmp = Temp->new("meth");
    return $self->{x};
}
sub DESTROY {
    push @events, "D:$_[0]{id}";
}

package Temp;
sub new {
    my ($class, $tag) = @_;
    $live_temps++;
    return bless { tag => $tag }, $class;
}
sub DESTROY {
    $live_temps--;
}

package Guard;
sub new {
    my ($class, $cb) = @_;
    return bless { cb => $cb }, $class;
}
sub DESTROY {
    $_[0]{cb}->() if $_[0]{cb};
}

package main;

sub f_shift_blessed {
    my $x = shift;
    my $tmp = Temp->new("func_obj");
    return $x->{x};
}

sub f_shift_href {
    my $x = shift;
    my $tmp = Temp->new("func_href");
    return $x->{x};
}

sub sub_with_temp {
    my $tmp = Obj->new("sub_tmp");
    push @events, "before_sub_ret";
    return 1;
}

# 1. Bounded retention across many calls inside list-context map
{
    my $o = Obj->new("invocant");
    my $h = { x => 7 };
    my $n = 200;
    my $max_live_during_map = 0;

    my @r_meth = map {
        for (1 .. $n) {
            $o->get_shift;
            $max_live_during_map = $live_temps if $live_temps > $max_live_during_map;
        }
        1;
    } 1 .. 1;
    is($max_live_during_map, 0, 'method call with my $self = shift inside map does not accumulate live temps');
    is($live_temps, 0, 'all method call temps destroyed after map');

    $max_live_during_map = 0;
    my @r_obj = map {
        for (1 .. $n) {
            Obj::get_shift($o);
            $max_live_during_map = $live_temps if $live_temps > $max_live_during_map;
        }
        1;
    } 1 .. 1;
    is($max_live_during_map, 0, 'function call with blessed ref inside map does not accumulate live temps');
    is($live_temps, 0, 'all blessed-arg function call temps destroyed after map');

    $max_live_during_map = 0;
    my @r_href = map {
        for (1 .. $n) {
            f_shift_href($h);
            $max_live_during_map = $live_temps if $live_temps > $max_live_during_map;
        }
        1;
    } 1 .. 1;
    is($max_live_during_map, 0, 'function call with unblessed hashref inside map does not accumulate live temps');
    is($live_temps, 0, 'all hashref-arg function call temps destroyed after map');

    $max_live_during_map = 0;
    my @r_fobj = map {
        for (1 .. $n) {
            f_shift_blessed($o);
            $max_live_during_map = $live_temps if $live_temps > $max_live_during_map;
        }
        1;
    } 1 .. 1;
    is($max_live_during_map, 0, 'f_shift_blessed inside map does not accumulate live temps');
    is($live_temps, 0, 'all f_shift_blessed temps destroyed after map');
}
@events = ();

# 2. Lifetime semantics in map: callee temps destroyed on sub return, block returns kept until @r cleared
{
    my @r = map {
        sub_with_temp();
        push @events, "after_sub";
        Obj->new("ret$_");
    } 1 .. 2;
    push @events, "after_map";
    @r = ();
    push @events, "after_clear";

    is_deeply(
        [ @events[0 .. 6] ],
        [
            'before_sub_ret', 'D:sub_tmp', 'after_sub',
            'before_sub_ret', 'D:sub_tmp', 'after_sub',
            'after_map',
        ],
        'map destroys callee temps on sub return while preserving block return values until after_map'
    );
    is_deeply(
        [ sort @events[7 .. 8] ],
        [ 'D:ret1', 'D:ret2' ],
        'map block return values are destroyed when @r is cleared'
    );
    is($events[9], 'after_clear', 'after_clear follows destruction of @r elements');
}
@events = ();

# 3. Nested void-context map inside list-context map
{
    my @outer = map {
        my $outer_id = $_;
        my $max_inner_live = 0;
        map {
            my $tmp = Temp->new("void_inner");
            $max_inner_live = $live_temps if $live_temps > $max_inner_live;
            1;
        } 1 .. 20;
        is($max_inner_live, 1, "void-context inner map (outer $_) does not accumulate live temps");
        Obj->new("outer$outer_id");
    } 1 .. 2;
    push @events, "after_outer_map";
    @outer = ();
    push @events, "after_outer_clear";

    is($events[0], 'after_outer_map', 'outer map return values survive nested void-context map');
    is_deeply(
        [ sort @events[1 .. 2] ],
        [ 'D:outer1', 'D:outer2' ],
        'outer map return values are destroyed when @outer is cleared'
    );
    is($events[3], 'after_outer_clear', 'after_outer_clear follows destruction of @outer elements');
}
@events = ();

# 4. List assignment (setFromList) flush suppression scoped to current mark
{
    my ($a, $b) = (sub_with_temp(), Obj->new("rhs_ret"));
    push @events, "after_assign";
    $b = undef;
    push @events, "after_clear";

    is_deeply(
        \@events,
        [ 'before_sub_ret', 'D:sub_tmp', 'after_assign', 'D:rhs_ret', 'after_clear' ],
        'list assignment destroys RHS sub temp on return while preserving RHS return value'
    );
}
@events = ();

# 5. List assignment nested inside map with sub call on RHS
{
    my @r = map {
        my ($a, $b) = (Obj->new("pair$_"), sub_with_temp());
        push @events, "inside_map$_";
        $a;
    } 1 .. 2;
    push @events, "after_map";
    @r = ();
    push @events, "after_clear";

    is_deeply(
        [ @events[0 .. 6] ],
        [
            'before_sub_ret', 'D:sub_tmp', 'inside_map1',
            'before_sub_ret', 'D:sub_tmp', 'inside_map2',
            'after_map',
        ],
        'list assignment inside map protects its RHS values while sub temps drain on return'
    );
    is_deeply(
        [ sort @events[7 .. 8] ],
        [ 'D:pair1', 'D:pair2' ],
        'protected pair values are destroyed when @r is cleared'
    );
    is($events[9], 'after_clear', 'after_clear follows destruction of protected pair values');
}
@events = ();

# 6. Array literal (EmitLiteral) flush suppression scoped to current mark
{
    my $aref = [ sub_with_temp(), Obj->new("lit_elem") ];
    push @events, "after_literal";
    $aref = undef;
    push @events, "after_clear";

    is_deeply(
        \@events,
        [ 'before_sub_ret', 'D:sub_tmp', 'after_literal', 'D:lit_elem', 'after_clear' ],
        'array literal destroys element sub temp on return while preserving earlier element'
    );
}
@events = ();

# 7. Scalar reference overwrite (setLargeRefCounted) flush suppression scoped to current mark
{
    my $holder = Guard->new(sub {
        sub_with_temp();
        push @events, "after_guard_sub";
    });
    $holder = Obj->new("new_val");
    push @events, "after_overwrite";
    $holder = undef;
    push @events, "after_clear";

    is_deeply(
        \@events,
        [ 'before_sub_ret', 'D:sub_tmp', 'after_guard_sub', 'after_overwrite', 'D:new_val', 'after_clear' ],
        'scalar overwrite destroys guard DESTROY sub temp on return while preserving new value'
    );
}

done_testing();
