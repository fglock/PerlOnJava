use strict;
use warnings;
use Test::More;

# The active argument array must keep its cells and their referents alive for
# the whole call without any owner besides the call frame itself.

my @log;
{
    package ArgFrameGuard;
    sub new { my ($class, $name) = @_; return bless { name => $name }, $class }
    sub name { return $_[0]{name} }
    sub DESTROY { push @log, "destroy $_[0]{name}" }
}

sub drop_args_reference {
    my $ref = \@_;
    undef $ref;
    push @log, 'body ' . $_[0]->name;
    return ref $_[0];
}

@log = ();
is(drop_args_reference(ArgFrameGuard->new('a')), 'ArgFrameGuard',
    'temporary argument survives a dropped reference to @_');
is_deeply(\@log, ['body a', 'destroy a'],
    'temporary argument is destroyed after the call, not inside it');

{
    package ArgFrameObject;
    sub new { return bless {}, shift }
    sub drop_args_reference {
        my $ref = \@_;
        undef $ref;
        push @log, 'method ' . $_[1]->name;
        return scalar @_;
    }
    sub shift_invocant {
        my $self = shift;
        my ($guard) = @_;
        push @log, 'shifted ' . $guard->name;
        return $self;
    }
    sub pass_through { &ArgFrameObject::count_args }
    sub tail_call { goto &ArgFrameObject::count_args }
    sub count_args { push @log, 'count ' . $_[1]->name; return scalar @_ }
}

my $object = ArgFrameObject->new;

@log = ();
is($object->drop_args_reference(ArgFrameGuard->new('b')), 2,
    'method argument survives a dropped reference to @_');
is_deeply(\@log, ['method b', 'destroy b'], 'method argument destroyed after the call');

@log = ();
is($object->shift_invocant(ArgFrameGuard->new('c')), $object,
    'invocant shifted out of @_ is returned');
is_deeply(\@log, ['shifted c', 'destroy c'], 'argument outlives the shifted invocant');

@log = ();
is($object->pass_through(ArgFrameGuard->new('d')), 2, 'shared @_ reaches the inner sub');
is_deeply(\@log, ['count d', 'destroy d'], 'shared @_ argument destroyed after the outer call');

@log = ();
is($object->tail_call(ArgFrameGuard->new('e')), 2, 'goto &sub keeps the argument array');
is_deeply(\@log, ['count e', 'destroy e'], 'tail-call argument destroyed after the call');

sub keep_args { return \@_ }

@log = ();
{
    my $kept = keep_args(ArgFrameGuard->new('f'), 5);
    is(scalar @$kept, 2, 'returned reference to @_ keeps both cells');
    is(ref $kept->[0], 'ArgFrameGuard', 'returned @_ keeps its first cell');
    is($kept->[1], 5, 'returned @_ keeps its second cell');
}

sub alias_store { $_[0] = ArgFrameGuard->new('h'); return 1 }

@log = ();
{
    my $slot = ArgFrameGuard->new('g');
    alias_store($slot);
    is_deeply(\@log, ['destroy g'], 'assignment through @_ releases the old referent');
    is($slot->name, 'h', 'assignment through @_ reaches the caller variable');
}
is_deeply(\@log, ['destroy g', 'destroy h'], 'aliased value released with the caller variable');

sub depth {
    my ($guard, $level) = @_;
    return $level == 0 ? $guard->name : depth($guard, $level - 1);
}

@log = ();
is(depth(ArgFrameGuard->new('i'), 50), 'i', 'argument survives nested frames');
is_deeply(\@log, ['destroy i'], 'nested-frame argument destroyed once');

my @elements = (ArgFrameGuard->new('j'));
sub read_element { return $_[0]->name }
@log = ();
is(read_element($elements[0]), 'j', 'array element passed as an argument');
is_deeply(\@log, [], 'array element argument is not released by the call');
@elements = ();
is_deeply(\@log, ['destroy j'], 'array element released when its array is cleared');

done_testing;
