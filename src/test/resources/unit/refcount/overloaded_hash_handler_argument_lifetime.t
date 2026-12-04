use strict;
use warnings;
use Test::More;
use B qw(svref_2object);

our $destroyed = 0;
our $dereferences = 0;
{
    package OverloadedHashHandlerOwner;
    use overload '%{}' => sub { ++$main::dereferences; $_[0] }, fallback => 1;
    sub clone { bless { %{ $_[0] } }, ref $_[0] }
    sub DESTROY { ++$main::destroyed }
}

my $shared = bless {}, 'OverloadedHashHandlerReferent';
my $root = bless { item => $shared }, 'OverloadedHashHandlerOwner';
my $initial = svref_2object($shared)->REFCNT;
my %callback = (replace => sub { my $copy = $_[0]->clone; return $_[0] = $copy });
sub operation {
    my $value = $root->clone;
    $callback{replace}->($value);
    return $value;
}
for (1 .. 5) { my $value = operation() }

ok($dereferences > 0, 'an explicit hash dereference handler still runs');
is($destroyed, 10, 'temporary objects are destroyed after each call');
is(svref_2object($shared)->REFCNT, $initial, 'their hash slots release the shared referent');
done_testing();
