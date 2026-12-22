use strict;
use warnings;
use Test::More;
use Const::XS qw(all);

const my $constant => 'fixed';
is($constant, 'fixed', 'const sets a scalar value');
is(is_readonly($constant), 1, 'const locks the scalar');
eval { $constant = 'changed' };
like($@, qr/Modification of a read-only value attempted/,
    'const prevents scalar assignment');

my $scalar = 'open';
make_readonly($scalar);
is(is_readonly($scalar), 1, 'make_readonly locks a scalar');
eval { $scalar = 'closed' };
like($@, qr/Modification of a read-only value attempted/,
    'a locked scalar cannot be changed');
unmake_readonly($scalar);
$scalar = 'writable again';
is($scalar, 'writable again', 'unmake_readonly unlocks a scalar');
is(is_readonly($scalar), 0, 'unlocked scalar reports writable');

my $nested = {
    items => [ 'first', { value => 'deep' } ],
};
make_readonly($nested);
is(is_readonly($nested), 1, 'make_readonly locks a nested structure');
eval { $nested->{items}[1]{value} = 'changed' };
like($@, qr/Modification of a read-only value attempted/,
    'nested scalar values are locked');
eval { $nested->{missing} = 1 };
like($@, qr/Attempt to access disallowed key 'missing'/,
    'locked hashes reject new keys');
unmake_readonly($nested);
$nested->{items}[1]{value} = 'writable';
is($nested->{items}[1]{value}, 'writable',
    'unmake_readonly unlocks nested values');

my $cycle = {};
$cycle->{self} = $cycle;
make_readonly($cycle);
is(is_readonly($cycle), 1, 'cyclic structures can be made readonly');
unmake_readonly($cycle);
$cycle->{changed} = 1;
is($cycle->{changed}, 1, 'cyclic structures can be made writable again');

my $readonly_copy = make_readonly_ref({ value => [ 1, 2 ] });
eval { $readonly_copy->{value}[0] = 3 };
like($@, qr/Modification of a read-only value attempted/,
    'make_readonly_ref locks nested data');
$readonly_copy = { value => [ 3 ] };
is($readonly_copy->{value}[0], 3,
    'make_readonly_ref does not lock the receiving scalar');

const my @constant_array => 1, { value => 2 };
is(is_readonly(@constant_array), 1, 'const locks arrays');
eval { $constant_array[0] = 4 };
like($@, qr/Modification of a read-only value attempted/,
    'const locks array element scalars');
eval { $constant_array[1]{value} = 3 };
like($@, qr/Modification of a read-only value attempted/,
    'const locks nested array values');

const my %constant_hash => ( value => 1, nested => { value => 2 } );
is(is_readonly(%constant_hash), 1, 'const locks hashes');
eval { $constant_hash{nested}{value} = 3 };
like($@, qr/Modification of a read-only value attempted/,
    'const locks nested hash values');
eval { my $missing = $constant_hash{missing} };
like($@, qr/Attempt to access disallowed key 'missing'/,
    'const rejects reads of unknown hash keys');
ok(!exists $constant_hash{missing},
    'exists checks missing keys safely on a constant hash');
eval { delete $constant_hash{nested} };
like($@, qr/Attempt to delete readonly key 'nested' from a restricted hash/,
    'const prevents deleting a readonly value');

done_testing();
