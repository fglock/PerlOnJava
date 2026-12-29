use strict;
use warnings;
use Test::More;
use Time::HiRes qw(time sleep);
use IO::Select;

# Event loops such as POE register timers against an absolute deadline.
# A wait that returns before its timeout would let a timer fire early and
# reorder events, so no timed wait may return before the requested time.
pipe(my $reader, my $writer) or die "pipe: $!";
my $tolerance = 0.0002;    # clock granularity, not scheduling slack

my %early;
my $samples = 0;
for my $timeout (0.001, 0.0019, 0.003, 0.010, 0.0105, 0.0109, 0.0209) {
    for (1 .. 20) {
        my $start = time;
        select(undef, undef, undef, $timeout);
        $early{select_4arg}++ if time - $start < $timeout - $tolerance;

        $start = time;
        IO::Select->new($reader)->can_read($timeout);
        $early{io_select}++ if time - $start < $timeout - $tolerance;

        $start = time;
        sleep($timeout);
        $early{hires_sleep}++ if time - $start < $timeout - $tolerance;
        $samples += 3;
    }
}

is(scalar(keys %early), 0, "no timed wait returned early in $samples samples")
    or diag join ', ', map { "$_=$early{$_}" } sort keys %early;

done_testing;
