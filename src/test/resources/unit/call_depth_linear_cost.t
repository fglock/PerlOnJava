use strict;
use warnings;
no warnings 'recursion';
use Test::More;
use Time::HiRes qw(time);

# Returning from a subroutine must not walk the active call frames: the cost
# of one call has to stay independent of the recursion depth.

sub descend {
    my ($level) = @_;
    return $level == 0 ? 0 : 1 + descend($level - 1);
}

sub seconds_per_call {
    my ($depth, $calls) = @_;
    my $rounds = int($calls / $depth);
    my $best;
    for my $trial (1 .. 5) {
        my $start = time;
        my $total = 0;
        $total += descend($depth) for 1 .. $rounds;
        my $elapsed = time - $start;
        die "wrong recursion result" unless $total == $rounds * $depth;
        $best = $elapsed if !defined $best || $elapsed < $best;
    }
    return $best / ($rounds * $depth);
}

my $calls = 150_000;
is(descend(3000), 3000, 'deep recursion returns its depth');

seconds_per_call(30, $calls);       # warm up both shapes before timing
seconds_per_call(3000, $calls);
my $shallow = seconds_per_call(30, $calls);
my $deep = seconds_per_call(3000, $calls);
my $ratio = $deep / $shallow;

cmp_ok($ratio, '<', 4, 'per-call cost does not grow with recursion depth')
    or diag sprintf('depth 30: %.0f ns/call, depth 3000: %.0f ns/call',
        $shallow * 1e9, $deep * 1e9);

done_testing;
