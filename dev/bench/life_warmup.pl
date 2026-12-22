#!/usr/bin/env perl
use strict;
use warnings;
use FindBin qw($RealBin);
use Time::HiRes qw(time);

my $root = "$RealBin/../..";
my $generations = shift(@ARGV) // 5000;
my $chunk_size = shift(@ARGV) // 250;
die "generation and chunk counts must be positive integers\n"
    unless $generations =~ /^\d+$/ && $generations > 0
        && $chunk_size =~ /^\d+$/ && $chunk_size > 0;
local $ENV{PERLONJAVA_LIFE_BENCH_LOAD} = 1;
my $loaded = do "$root/examples/life_bitpacked.pl";
die "could not load life_bitpacked.pl: $@ $!\n" unless $loaded;

my (@rates, $total_start);
$total_start = time;
for (my $done = 0; $done < $generations;) {
    my $count = $generations - $done;
    $count = $chunk_size if $count > $chunk_size;
    my $start = time;
    main::benchmark_life_flat64(128, 100, $count);
    my $elapsed = time - $start;
    $elapsed = 1e-9 if $elapsed <= 0;
    my $rate = $count * 128 * 100 / 1_000_000 / $elapsed;
    push @rates, $rate;
    $done += $count;
    printf "chunk\t%d\t%d\t%.6f\t%.3f\n", scalar(@rates), $done,
        $elapsed, $rate;
}
my $best = 0;
for my $rate (@rates) {
    $best = $rate if $rate > $best;
}
my $threshold = $best * 0.9;
my $warmup = 0;
for my $i (0 .. $#rates) {
    if ($rates[$i] >= $threshold) {
        $warmup = $i * $chunk_size;
        last;
    }
}
my $total = time - $total_start;
printf "summary\tbest_mcells_per_second=%.3f\twarmup_generations=%d\ttotal_seconds=%.6f\ttotal_mcells_per_second=%.3f\n",
    $best, $warmup, $total, $generations * 128 * 100 / 1_000_000 / $total;
