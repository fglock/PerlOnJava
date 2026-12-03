use strict;
use warnings;
use Scalar::Util qw(refaddr);
use Test::More tests => 3;

my @callbacks;
for (1 .. 3) {
    push @callbacks, sub { 42 };
}

is(refaddr($callbacks[0]), refaddr($callbacks[1]),
    'repeated noncapturing anonymous sub expressions reuse their CV');
is(refaddr($callbacks[1]), refaddr($callbacks[2]),
    'CV identity remains stable across later evaluations');
is($callbacks[2]->(), 42, 'the reused CV remains callable');
