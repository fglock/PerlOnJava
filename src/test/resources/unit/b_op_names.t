use strict;
use warnings;
use Test::More tests => 7;
use B qw(OPf_KIDS ppname svref_2object);

is(OPf_KIDS, 4, 'operation child flag value');
is(ppname(0), 'pp_null', 'opcode zero is null');
is(ppname(1), 'pp_stub', 'opcode one is stub');
is(ppname(23), 'pp_bless', 'opcode 23 follows released Perl numbering');
is(ppname(-1), undef, 'negative opcode is out of range');
is(ppname(100_000), undef, 'large opcode is out of range');
my $cv = svref_2object(sub { 42 });
my $root = $cv->ROOT;
is(ppname($root->type), 'pp_' . $root->name, 'resolves a CV root opcode back to its name');
