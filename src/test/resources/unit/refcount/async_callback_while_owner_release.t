use strict;
use warnings;
use Test::More;

package AsyncCallbackWhileOwnerRelease;
our ($LIVE, $MAX) = (0, 0);
sub new {
    my ($class) = @_;
    $LIVE++;
    $MAX = $LIVE if $LIVE > $MAX;
    return bless {}, $class;
}
sub DESTROY { $LIVE-- }

package main;
my @queue;
my $remaining = 10;
sub postpone (&) { push @queue, shift }
sub step {
    my $object = AsyncCallbackWhileOwnerRelease->new;
    --$remaining;
    my @callbacks = (
        sub { die 'captured object missing' unless defined $object },
        sub { die 'captured object missing' unless defined $object },
    );
    postpone {
        foreach my $callback (@callbacks) {
            $callback->();
        }
        postpone(\&step) if $remaining > 0;
    };
}
sub run_events {
    &{ shift @queue } while @queue;
}
postpone(\&step);
run_events();

is($AsyncCallbackWhileOwnerRelease::MAX, 1,
    'a completed async callback releases its captures before the next callback');
is($AsyncCallbackWhileOwnerRelease::LIVE, 0,
    'all callback captures are released after the event queue drains');
done_testing;
