use strict;
use warnings;
use Test::More;

# Closures that call a named subroutine each carry a compiled call site.
# Creating many of them, letting most go, and then redefining or deleting
# the target must still route the surviving closures' calls correctly.

no warnings 'redefine';
sub target { 'first' }

my @kept;
for my $i (1 .. 3000) {
    my $closure = sub { target() . ":$i" };
    push @kept, $closure if $i % 1000 == 0;
    $closure->() eq "first:$i" or die "call $i failed";
}
is scalar(@kept), 3, 'kept three closures';
is $kept[0]->(), 'first:1000', 'kept closure calls the original definition';

*target = sub { 'second' };
is $kept[1]->(), 'second:2000', 'kept closure sees the redefined sub';
is((sub { target() })->(), 'second', 'new closure sees the redefined sub');

eval q{ sub target { 'third' } 1 } or die $@;
is $kept[2]->(), 'third:3000', 'kept closure sees a sub redefined by eval';

undef @kept;
my $late = sub { target() };
is $late->(), 'third', 'closure created after others were released';

done_testing;
