use strict;
use warnings;
use Benchmark qw(timethis);

# Same hot loop as the "method" workload in three_engine/worker.pl, timed with
# Benchmark::timethis so the two harnesses can be compared on identical code.
# One timethis iteration is one 1000-operation batch, as in the worker.
# BENCH_CPU_SECONDS sets the minimum CPU time (default 5).

my $cpu_seconds = $ENV{BENCH_CPU_SECONDS} || 5;
my $expected = 1001000;

my ($object, $sink);
{
    package ThreeEngineBenchObject;
    sub tick {
        $_[0]->{x}++;
        $_[0]->{y}++;
        $_[0]->{x} + $_[0]->{y};
    }
}
$object = bless { x => 0, y => 0 }, 'ThreeEngineBenchObject';

sub batch {
    $sink = 0;
    $object->{x} = 0;
    $object->{y} = 0;
    for (1 .. 1000) { $sink += $object->tick(); }
}

my $t = timethis(-$cpu_seconds, \&batch, 'method');
my ($real, $user, $system, $iterations) = @$t[0, 1, 2, 5];
my $cpu = $user + $system;
die "checksum mismatch: got $sink, expected $expected\n" unless $sink == $expected;
printf "method: %.0f operations per CPU second, %.0f per wall second\n",
    1000 * $iterations / $cpu, $real > 0 ? 1000 * $iterations / $real : 0;
