use strict;
use warnings;
use Benchmark qw(timethis);

# Same hot loop as the "string" workload in three_engine/worker.pl, timed with
# Benchmark::timethis so the two harnesses can be compared on identical code.
# One timethis iteration is one 1000-operation batch, as in the worker.
# BENCH_CPU_SECONDS sets the minimum CPU time (default 5).

my $cpu_seconds = $ENV{BENCH_CPU_SECONDS} || 5;
my $expected = 9000;

my $sink;

sub batch {
    $sink = 0;
    for (1 .. 1000) {
        my $value = 'alpha-1234-beta';
        $sink += length('ALPHA' . reverse(substr($value, 6, 4)));
    }
}

my $t = timethis(-$cpu_seconds, \&batch, 'string');
my ($real, $user, $system, $iterations) = @$t[0, 1, 2, 5];
my $cpu = $user + $system;
die "checksum mismatch: got $sink, expected $expected\n" unless $sink == $expected;
printf "string: %.0f operations per CPU second, %.0f per wall second\n",
    1000 * $iterations / $cpu, $real > 0 ? 1000 * $iterations / $real : 0;
