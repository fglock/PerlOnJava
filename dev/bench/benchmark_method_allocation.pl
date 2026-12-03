use strict;
use warnings;
BEGIN { $ENV{PERLONJAVA_BENCH_LOAD_ONLY} = 1 }
do './dev/bench/benchmark_method.pl' or die "load failed: $@ $!";
my $result;
for (1 .. 100) {
    main::benchmark_method_reset();
    $result = main::benchmark_method_batch();
}
print "result=$result\n";
