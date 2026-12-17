use strict;
use warnings;
use Test::More;
use threads;
use threads::shared;
use Time::HiRes qw(sleep);

# A detached thread that installed $SIG{KILL} must receive threads->kill('KILL'),
# which is how t/test.pl cancels its watchdog.

sub spawn {
    my ($detach, $state) = @_;
    my $t = threads->create(sub {
        $SIG{KILL} = sub { $$state = 'killed'; threads->exit(); };
        $$state = 'ready';
        threads->detach() if $detach;
        sleep(0.05) for 1 .. 100;    # 5 seconds unless signalled
        $$state = 'timed out';
    });
    my $n = 0;
    sleep(0.05) while $$state ne 'ready' && $n++ < 200;
    sleep(0.2);
    return $t;
}

# Positive control: joinable thread is signalled.
{
    my $state :shared = 'init';
    my $t = spawn(0, \$state);
    my $r = $t->kill('KILL');
    ok($r, 'kill on a joinable thread returns the thread');
    $t->join;
    is($state, 'killed', 'joinable thread ran its KILL handler');
}

# Detached thread with a handler is signalled too.
{
    my $state :shared = 'init';
    my $t = spawn(1, \$state);
    $t->kill('KILL');
    my $n = 0;
    sleep(0.1) while $state eq 'ready' && $n++ < 30;
    is($state, 'killed', 'detached thread ran its KILL handler');
}

# Reverse edge: nobody signals, the thread runs to completion.
{
    my $state :shared = 'init';
    my $t = threads->create(sub {
        $SIG{KILL} = sub { $state = 'killed'; threads->exit(); };
        threads->detach();
        $state = 'done';
    });
    my $n = 0;
    sleep(0.1) while $state ne 'done' && $n++ < 50;
    sleep(0.2);
    is($state, 'done', 'unsignalled detached thread completes normally');
}

done_testing;
