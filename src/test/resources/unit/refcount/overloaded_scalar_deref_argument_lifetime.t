use strict;
use warnings;
use Test::More;
use B qw(svref_2object);

our $destroyed = 0;
{
    package OverloadedScalarCloneOwner;
    use overload '""' => sub { 'object' }, fallback => 1;
    sub clone { my $value = ${ $_[0] }; bless \$value, ref $_[0] }
    sub DESTROY { ++$main::destroyed }
}

my $shared = bless {}, 'OverloadedScalarCloneReferent';
my $slot = $shared;
my $root = bless \$slot, 'OverloadedScalarCloneOwner';
my $initial = svref_2object($shared)->REFCNT;
my %callback = (replace => sub { my $copy = $_[0]->clone; return $_[0] = $copy });
sub operation {
    my $value = $root->clone;
    $callback{replace}->($value);
    return $value;
}
for (1 .. 5) { my $value = operation() }

is($destroyed, 10, 'both temporary overloaded scalars are destroyed after each call');
is(svref_2object($shared)->REFCNT, $initial, 'their scalar slots release the shared referent');
done_testing();
