use strict;
use warnings;
use Test::More;

# Pushing and iterating lexical references over a large array must stay
# linear. Quadratic ownership bookkeeping makes this loop take minutes.
my $n = 150_000;
my @cells;
for my $i (1 .. $n) {
    my $v = "v$i";
    push @cells, \$v;
}
is(scalar(@cells), $n, 'pushed all references');

my $sum = 0;
for my $r (@cells) {
    $sum += length($$r);
}
ok($sum > $n, 'iterated all references');

my @built = map { my $v = "v$_"; \$v } 1 .. $n;
is(scalar(@built), $n, 'map built all references');

done_testing;
