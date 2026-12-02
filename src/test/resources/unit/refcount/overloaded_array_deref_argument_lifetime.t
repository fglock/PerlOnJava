use strict;
use warnings;
use Test::More;
use B qw(svref_2object);

our $destroyed = 0;
{
    package OverloadedArrayCloneOwner;
    use overload '""' => sub { 'object' }, fallback => 1;
    sub clone { bless [ @{ $_[0] } ], ref $_[0] }
    sub DESTROY { ++$main::destroyed }
}

my $shared = bless {}, 'OverloadedArrayCloneReferent';
my $root = bless [ $shared ], 'OverloadedArrayCloneOwner';
my $initial = svref_2object($shared)->REFCNT;
my %callback = (replace => sub { my $copy = $_[0]->clone; return $_[0] = $copy });
sub operation {
    my $value = $root->clone;
    $callback{replace}->($value);
    return $value;
}
for (1 .. 5) { my $value = operation() }

is($destroyed, 10, 'both temporary overloaded arrays are destroyed after each call');
is(svref_2object($shared)->REFCNT, $initial, 'their array slots release the shared referent');
done_testing();
