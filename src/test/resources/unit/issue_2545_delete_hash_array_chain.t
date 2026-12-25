use strict;
use warnings;
use Test::More tests => 4;

my %store = (obj => [qw(a b c)]);
my $trailing = delete $store{obj}[2];
is($trailing, 'c', 'delete returns the trailing array element');
is_deeply($store{obj}, [qw(a b)], 'delete removes a trailing element through a hash dereference');

%store = (obj => [qw(a b c)]);
my $middle = delete $store{obj}[1];
is($middle, 'b', 'delete returns a non-trailing array element');
is_deeply($store{obj}, ['a', undef, 'c'], 'delete leaves a hole for a non-trailing element');
