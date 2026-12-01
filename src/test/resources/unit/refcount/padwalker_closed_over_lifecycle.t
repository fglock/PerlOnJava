use strict;
use warnings;
use Test::More tests => 2;
use Devel::Cycle qw(find_cycle);

our $destroyed = 0;

{
    package PadWalker::ClosedOverLifecycleProbe;

    sub DESTROY {
        $main::destroyed++;
    }
}

{
    my $watcher = bless {}, 'PadWalker::ClosedOverLifecycleProbe';
    my $callback = sub { $watcher };

    find_cycle($callback);
    undef $callback;
}

is($destroyed, 1,
    'cycle inspection releases a captured object when its scope ends');

{
    my $watcher = bless {}, 'PadWalker::ClosedOverLifecycleProbe';
    my $callback = sub { $watcher };

    find_cycle($callback);
    undef $callback;
}

is($destroyed, 2,
    'repeated cycle inspection releases each captured object exactly once');
