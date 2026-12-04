use strict;
use warnings;
use Test::More;
use B qw(svref_2object);

our $destroyed = 0;
our $comparisons = 0;
{
    package OverloadedCompareOwner;
    use overload '<=>' => sub { ++$main::comparisons; 1 }, fallback => 1;
    sub clone { bless { %{ $_[0] } }, ref $_[0] }
    sub DESTROY { ++$main::destroyed }
}

my $shared = bless {}, 'OverloadedCompareReferent';
my $root = bless { item => $shared }, 'OverloadedCompareOwner';
my $initial = svref_2object($shared)->REFCNT;
my %callback = (replace => sub { my $copy = $_[0]->clone; return $_[0] = $copy if $copy > $_[0] });
sub operation {
    my $value = $root->clone;
    $callback{replace}->($value);
    return $value;
}
for (1 .. 5) { my $value = operation() }

is($comparisons, 5, 'the generated comparison invokes the spaceship overload');
is($destroyed, 10, 'temporary compared objects are destroyed after each call');
is(svref_2object($shared)->REFCNT, $initial, 'their hash slots release the shared referent');
done_testing();
