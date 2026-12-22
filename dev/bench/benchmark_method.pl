use strict;
use warnings;
use Benchmark;

{ package Foo;
  sub new {
      my ($class) = @_;
      return bless { x => 1, y => 2 }, $class;
  }
  sub add {
      my ($self, $k) = @_;
      $self->{x} += $k;
      $self->{y} += $k;
      return $self->{x} + $self->{y};
  }
}

my $o = Foo->new();
my $sink = 0;

sub loop_method_call {
    my $i = 0;
    while ($i < 20000) {
        $sink += $o->add(1);
        $i++;
    }
}

sub loop_method_call_lexical {
    my $i = 0;
    my $one = 1;
    while ($i < 20000) {
        $sink += $o->add($one);
        $i++;
    }
}

sub loop_method_call_unused {
    my $i = 0;
    while ($i < 20000) {
        $sink += $o->add(1, 0);
        $i++;
    }
}

sub benchmark_method_reset {
    $o->{x} = 1;
    $o->{y} = 2;
}

sub benchmark_method_batch {
    $sink = 0;
    loop_method_call();
    return $sink;
}

sub benchmark_method_lexical_batch {
    $sink = 0;
    loop_method_call_lexical();
    return $sink;
}

sub benchmark_method_unused_batch {
    $sink = 0;
    loop_method_call_unused();
    return $sink;
}

unless ($ENV{PERLONJAVA_BENCH_LOAD_ONLY}) {
    timethis(500, sub { $sink = 0; loop_method_call() });
    print "done $sink\n";
}

1;
