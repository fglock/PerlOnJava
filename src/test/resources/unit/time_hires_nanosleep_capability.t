use strict;
use warnings;
use Test::More;
use Time::HiRes ();

my $supported = eval { Time::HiRes::d_nanosleep() };
like($supported // '', qr/\A[01]\z/, 'nanosleep capability is a boolean');

my $imported = eval {
    Time::HiRes->import('d_nanosleep');
    d_nanosleep();
};
ok(defined($imported) && defined($supported) && $imported == $supported,
    'the requested import returns the same capability');

if (!defined($supported) || $supported) {
    is(Time::HiRes::nanosleep(0), 0, 'zero delay returns zero nanoseconds');
    my $short = 200_000;
    cmp_ok(Time::HiRes::nanosleep($short), '>=', $short,
        'a sub-millisecond sleep returns elapsed nanoseconds');

    eval { Time::HiRes::nanosleep(-1) };
    like($@, qr/negative time/, 'nanosleep rejects a negative delay');

    my $saw_timer = 0;
    local $SIG{ALRM} = sub { $saw_timer = 1 };
    my $requested = 3_000_000_000;
    alarm(1);
    my $interrupted = Time::HiRes::nanosleep($requested);
    alarm(0);
    ok($saw_timer, 'the alarm handler runs during nanosleep');
    ok($interrupted > 0 && $interrupted < $requested,
        'interrupted sleep returns elapsed nanoseconds before the requested deadline');
}

done_testing();
