use strict;
use warnings;
use Test::More;
use Time::HiRes ();

# Downstream test for POE 1.370 and POE::Component::Sequence 0.02.
# Supply those libraries and POE's IO::Pipely dependency via PERL5LIB.
# Standard Perl also needs an installed Class::MethodMaker.
our $clock;

BEGIN {
    $clock = 1_000;
    $ENV{POE_USE_POSIXRT} = 0;
    $ENV{POE_USE_HIRES} = 1;

    # POE reads this clock when it enqueues and dispatches events. Small
    # steps let immediate events clear its FIFO tie-breaker. The actions
    # advance the clock explicitly to cross the timer deadline.
    no warnings 'redefine';
    *Time::HiRes::time = sub () { $clock += 0.000002 };
}

use POE;
use POE::Component::Sequence;

for my $late_continuation (0, 1) {
    my @actions;
    my $sequence = POE::Component::Sequence->new();
    $sequence->add_action(sub {
        push @actions, 'first';
        $sequence->add_delay(0.01, sub { push @actions, 'timer' });
    });
    $sequence->add_action(sub {
        # The next action is posted only after this callback returns.
        $clock += 0.02 if $late_continuation;
    });
    $sequence->add_action(sub {
        push @actions, 'last';
        $clock += 0.02 unless $late_continuation;
    });
    $sequence->run();
    POE::Kernel->run();

    if ($late_continuation) {
        is_deeply(\@actions, [qw(first timer last)],
            'an expired timer precedes a later continuation');
    } else {
        is_deeply(\@actions, [qw(first last timer)],
            'a continuation posted before the deadline precedes the timer');
    }
}

done_testing();
