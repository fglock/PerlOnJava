use strict;
use warnings;
use Test::More;

# Two-dot flip-flop (..) evaluates the right-hand operand on the same iteration
# that the left-hand operand becomes true, returning "1E0" when both match.
my @two_dot;
for ("01", "1", "0", "1") {
    my $r = /0/ .. /1/;
    push @two_dot, $r;
}
is_deeply(\@two_dot, ["1E0", "", "1", "2E0"], ".. evaluates right operand on initial match");

# Three-dot flip-flop (...) defers the right-hand operand until the next iteration.
my @three_dot;
for ("01", "1", "0", "1") {
    my $r = /0/ ... /1/;
    push @three_dot, $r;
}
is_deeply(\@three_dot, ["1", "2E0", "1", "2E0"], "... defers right operand on initial match");

# Numeric line-number endpoints: 1..1 vs 1...1
my @num_two;
for my $n (1, 2) {
    local $. = $n;
    my $r = 1 .. 1;
    push @num_two, $r;
}
is_deeply(\@num_two, ["1E0", ""], "numeric 1..1 matches and closes on line 1");

done_testing();
