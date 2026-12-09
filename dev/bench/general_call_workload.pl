use strict;
use warnings;
use Time::HiRes qw(time);

my $workload = shift @ARGV;
my $root = $ENV{PERLONJAVA_REPO_ROOT} // '.';
require "$root/dev/bench/general_call_shapes.pl";
my ($batch, $expected) = PerlOnJava::Bench::CallShapes::get_batch($workload);

sub measure {
    my ($function, $seconds) = @_;
    my @before = times();
    my $start = time();
    my $operations = 0;
    my $result;
    while (time() - $start < $seconds) {
        $result = $function->();
        $operations += 512;
    }
    my $elapsed = time() - $start;
    my @after = times();
    return ($operations, $result, $elapsed,
            ($after[0] + $after[1]) - ($before[0] + $before[1]));
}

sub serve {
    $| = 1;
    print qq({"ready":true,"workload":"$workload"}\n);
    while (my $line = <STDIN>) {
        if ($line !~ /\A\s*\{\s*"seconds"\s*:\s*([0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)\s*\}\s*\z/ || $1 <= 0) {
            print qq({"error":"expected a positive seconds field"}\n);
            next;
        }
        my $seconds = 0 + $1;
        my ($operations, $result, $elapsed, $cpu) = measure($batch, $seconds);
        die "$workload checksum mismatch: got $result expected $expected\n"
                unless "$result" eq $expected;
        # Names and checksums come from the fixed workload table, not input.
        print qq({"workload":"$workload","target_seconds":$seconds,"wall_seconds":$elapsed,)
            . qq("cpu_seconds":$cpu,"operations":$operations,"operation_units":1,)
            . qq("work_units":$operations,"checksum":"$result","result_checksum":"$result",)
            . qq("checksum_verified":true}\n);
    }
}

serve();
