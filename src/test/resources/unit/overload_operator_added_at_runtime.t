use strict;
use warnings;
use Test::More;

# Whether a class has any overloaded operator is cached per class. Defining
# operators later, in the class or in a parent, must be seen by later
# operations on existing objects.

package MarkerOnly;
use overload ();
BEGIN { overload->import() }    # overload marker without operators
sub new { bless { v => $_[1] }, $_[0] }

package WithParent;
our @ISA = ('MarkerOnly');

package LateChild;
our @ISA = ('MarkerOnly');

package main;

my $x = MarkerOnly->new(1);
my $y = MarkerOnly->new(2);
my $same = eval { $x == $x ? 1 : 0 };
is $@, '', 'marker-only class compares without error';
is $same, 1, 'marker-only class uses native numeric equality';

my $child = WithParent->new(3);
like "$child", qr/^WithParent=HASH/, 'child stringifies natively before operators exist';

eval q{
    package MarkerOnly;
    use overload '""' => sub { 'MarkerOnly(' . $_[0]{v} . ')' }, fallback => 1;
    1;
} or die $@;

is "$x", 'MarkerOnly(1)', 'operator defined after first use applies to existing object';
my $late = LateChild->new(4);
is "$late", 'MarkerOnly(4)', 'operator defined in parent applies to a child class used later';
is "$x$y", 'MarkerOnly(1)MarkerOnly(2)', 'concatenation falls back to stringification';

done_testing;
