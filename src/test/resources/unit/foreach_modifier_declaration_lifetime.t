use strict;
use warnings;
use Test::More;

my @events;
{
    package ModifierLoopLifetime;
    sub new {
        my ($class, $value, $events) = @_;
        push @$events, "new $value";
        return bless [$value, $events], $class;
    }

    sub DESTROY {
        my ($value, $events) = @{$_[0]};
        push @$events, "destroy $value";
    }
}

{
    local $_ = 'outer topic';
    my @discard = ModifierLoopLifetime->new($_, \@events) for 1 .. 4;
    is_deeply(\@events, [
        'new 1', 'destroy 1', 'new 2', 'destroy 2',
        'new 3', 'destroy 3', 'new 4', 'destroy 4',
    ], 'the lexical array releases each value before the next iteration');
    is_deeply(\@discard, [], 'the enclosing lexical remains empty');
    is($_, 'outer topic', 'the original topic is restored');
}
{
    local $_ = 'outer topic';
    my @visited;
    my @discard = do {
        push @visited, $_;
        next if $_ == 2;
        last if $_ == 4;
        $_;
    } for 1 .. 5;
    is_deeply(\@visited, [1 .. 4], 'next and last still target the modifier loop');
    is_deeply(\@discard, [], 'loop control does not expose an inner lexical');
    is($_, 'outer topic', 'last restores the original topic');
}

{
    my @items;
    @items = $_ for 1 .. 4;
    is_deeply(\@items, [4], 'assigning an existing lexical preserves the final value');

    my @empty = die 'an empty loop must not enter its body' for ();
    is_deeply(\@empty, [], 'an empty loop still declares its enclosing lexical');
}

{
    my @continued;
    for (1 .. 3) {
        next if $_ == 2;
        last if $_ == 3;
    } continue {
        push @continued, $_;
    }
    is_deeply(\@continued, [1, 2], 'an explicit continue block runs on fallthrough and next');
}

{
    my @scalar_visits;
    my $value = do {
        my @discard = push @scalar_visits, $_ for 1 .. 2;
    };
    is($value, '', 'the modifier has the normal scalar foreach result');
    is_deeply(\@scalar_visits, [1 .. 2], 'scalar context still visits each item');

    my @list_visits;
    my @values = do {
        push @list_visits, $_ for my @items = (3, 4);
    };
    my @expected = do {
        my @items = (3, 4);
        for (@items) {
            push @list_visits, $_;
        }
    };
    is_deeply(\@values, \@expected, 'the modifier has the same list result as an explicit foreach');
    is_deeply(\@list_visits, [3, 4, 3, 4], 'both list-context loops visit each item');

    my @sources;
    push @sources, $_ for my @source = (5, 6);
    is_deeply(\@source, [5, 6], 'a declaration in the source stays visible after the modifier');
    is_deeply(\@sources, [5, 6], 'the source assignment still supplies the foreach values');
}

done_testing;
