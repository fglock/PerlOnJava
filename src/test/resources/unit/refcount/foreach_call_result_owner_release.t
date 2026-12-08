use strict;
use warnings;
use B qw(svref_2object);
use Test::More;

{
    package ForeachCallResultOwner::Thing;
    sub new { bless {}, shift }
}

sub refcount { svref_2object($_[0])->REFCNT }

my @observed;
for my $method (qw(cancel done fail)) {
    my $object = ForeachCallResultOwner::Thing->new;
    push @observed, refcount($object);
}

is_deeply(\@observed, [1, 1, 1],
    'foreach call results do not retain an extra referent owner');

done_testing();
