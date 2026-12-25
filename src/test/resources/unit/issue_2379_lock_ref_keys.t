use strict;
use warnings;
use Test::More;
use Hash::Util qw(lock_ref_keys lock_ref_keys_plus legal_ref_keys);

my $explicit = { present => 1 };
is(lock_ref_keys($explicit, qw(present allowed)), $explicit,
    'lock_ref_keys returns the same hash reference');
is_deeply([sort { $a cmp $b } legal_ref_keys($explicit)], [qw(allowed present)],
    'lock_ref_keys accepts the explicit key set');
ok(!exists $explicit->{allowed}, 'an allowed key does not become an entry');
$explicit->{allowed} = 2;
is($explicit->{allowed}, 2, 'an allowed absent key can be stored');

my $extra = { original => 3 };
is(lock_ref_keys_plus($extra, 'additional'), $extra,
    'lock_ref_keys_plus returns the same hash reference');
is_deeply([sort { $a cmp $b } legal_ref_keys($extra)], [qw(additional original)],
    'lock_ref_keys_plus preserves original keys and permits additional keys');
ok(!exists $extra->{additional}, 'an additional key remains absent');
$extra->{additional} = 4;
is($extra->{additional}, 4, 'an additional key can be stored');

for my $hash ($explicit, $extra) {
    my $success = eval { my $value = $hash->{forbidden}; 1 };
    ok(!$success, 'reading a forbidden key is rejected');
    like($@, qr/disallowed key 'forbidden'/, 'the error identifies the disallowed key');
}

done_testing;
