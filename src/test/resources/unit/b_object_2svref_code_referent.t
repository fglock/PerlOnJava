use strict;
use warnings;
use Test::More tests => 2;
use Scalar::Util qw(refaddr reftype);
use B ();

my $code = sub { 1 };
my $address = refaddr($code);
my $b_sv = bless \$address, 'B::SV';
my $resolved = $b_sv->object_2svref;

is(reftype($resolved), 'CODE', 'code referent remains a code reference');
is(refaddr($resolved), $address, 'resolved code reference preserves identity');
