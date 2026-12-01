use strict;
use warnings;
use Test::More;
use FindBin;
use lib "$FindBin::Bin/fixtures";
use Set::Scalar 1.29;

# Set::Scalar::Base::union() returns the accumulated object after `last`
# exits a foreach over @_. The interpreter must keep that local alive.
my $left = Set::Scalar->new('a' .. 'e');
my $right = Set::Scalar->new('c' .. 'g');
my $union = $left->union($right);
is_deeply([sort $union->members], [qw(a b c d e f g)],
    'union result remains populated after last exits the method loop');
is_deeply([sort $right->members], [qw(c d e f g)],
    'foreach cleanup preserves the argument set');

# These calls return a hash slice through elements()/member()/element().
# Scalar context must return the selected value, including undef for a miss.
my $set = Set::Scalar->new(qw(a b c 0));
my $member = $set->member('a');
is($member, 'a', 'member returns its selected value in scalar context');
my $zero = $set->element('0');
is($zero, '0', 'element preserves a false-looking selected value');
my $missing = $set->member('1');
ok(!defined $missing, 'missing member remains undef in scalar context');

done_testing;
