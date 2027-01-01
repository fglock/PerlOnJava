use strict;
use warnings;
use Test::More;

sub tail_do {
    local $_ = shift;
    do { /^(.*)$/; $1 };
}

sub ternary_do {
    local $_ = shift;
    0 ? 1 : do { /^(.*)$/; $1 };
}

sub multi_capture_do {
    local $_ = shift;
    do { /^([^:]+):(.*)$/; ($1, $2) };
}

sub bare_block_tail {
    local $_ = shift;
    { /^(.*)$/; $1 };
}

sub untaint_like {
    map { ref($_) ? [ untaint_like(@$_) ] : do { /^(.*)$/; $1 } } @_;
}

# Scalar context
is(tail_do("foo"), "foo", "tail do-block regex capture in scalar context");
is(ternary_do("bar"), "bar", "ternary do-block regex capture in scalar context");
is(bare_block_tail("baz"), "baz", "bare block regex capture in scalar context");

# List context
my @list_single = tail_do("qux");
is_deeply(\@list_single, ["qux"], "tail do-block regex capture in list context");

my @multi = multi_capture_do("left:right");
is_deeply(\@multi, ["left", "right"], "do-block multiple captures in list context");

# Void context (should not crash or corrupt)
my $void_ok = eval { tail_do("void_val"); 1 };
ok($void_ok, "tail do-block regex in void context succeeds");

# map and grep
my @mapped = map { do { /^(.*)$/; $1 } } ("alpha", "beta");
is_deeply(\@mapped, ["alpha", "beta"], "map with do-block regex capture");

my @mapped_multi = map { do { /^(\w+)=(\w+)$/; ($1, $2) } } ("a=1", "b=2");
is_deeply(\@mapped_multi, ["a", "1", "b", "2"], "map with multi-capture do-block");

my @grepped = grep { do { /^ok_(.*)$/; $1 } } ("no", "ok_yes", "ok_two");
is_deeply(\@grepped, ["ok_yes", "ok_two"], "grep with do-block regex capture");

# Net::DNS::_untaint pattern
my @untainted = untaint_like("127.0.0.1", [ "ns1", "ns2" ]);
is_deeply(\@untainted, ["127.0.0.1", [ "ns1", "ns2" ]], "recursive untaint map/do-block pattern");

# Outer regex state preservation
"outer_match" =~ /^(outer)_(match)$/;
my $inner = tail_do("inner_val");
is($inner, "inner_val", "inner do-block returns its own \$1");
is($1, "outer", "outer \$1 is preserved after do-block exits");
is($2, "match", "outer \$2 is preserved after do-block exits");

done_testing();
