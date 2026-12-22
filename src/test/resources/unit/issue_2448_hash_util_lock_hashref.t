use strict;
use warnings;
use Hash::Util qw(lock_hashref unlock_hashref);
use Test::More;

my $hash = { existing => 1 };
lock_hashref($hash);
is($hash->{existing}, 1, 'locked existing key remains readable');
eval { $hash->{missing} = 2 };
ok($@, 'locked hash rejects a missing key');
eval { delete $hash->{existing} };
ok($@, 'locked hash rejects deleting an existing key');
unlock_hashref($hash);
$hash->{missing} = 2;
is($hash->{missing}, 2, 'unlock permits adding a key');

done_testing();
