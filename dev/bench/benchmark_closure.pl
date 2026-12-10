use strict;
use warnings;
use Benchmark;

my ($a, $b, $c) = (1, 2, 3);

sub make_closure {
    my ($x, $y, $z) = @_;
    my $u = $x + 1;
    my $v = $y + 2;
    my $w = $z + 3;
    return sub {
        return $u + $v + $w + $a + $b + $c;
    };
}

my $f = make_closure(10, 20, 30);
sub make_implicit_closure {
    my ($x, $y, $z) = @_;
    my $u = $x + 1;
    my $v = $y + 2;
    my $w = $z + 3;
    return sub { $u + $v + $w + $a + $b + $c };
}
my $implicit_f = make_implicit_closure(10, 20, 30);
sub benchmark_closure_target { return $f }
sub benchmark_closure_implicit_target { return $implicit_f }
my $sink = 0;

sub loop_call_closure {
    my $i = 0;
    while ($i < 20000) {
        $sink += $f->();
        $i++;
    }
}

sub benchmark_closure_batch {
    $sink = 0;
    loop_call_closure();
    return $sink;
}

sub benchmark_closure_implicit_batch {
    $sink = 0;
    my $i = 0;
    while ($i < 20000) {
        $sink += $implicit_f->();
        $i++;
    }
    return $sink;
}

unless ($ENV{PERLONJAVA_BENCH_LOAD_ONLY}) {
    timethis(5000, sub { $sink = 0; loop_call_closure() });
    print "done $sink\n";
}

1;
