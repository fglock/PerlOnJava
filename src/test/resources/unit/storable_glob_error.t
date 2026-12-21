use strict;
use warnings;
use Test::More;
use Storable qw(store);

my $stored = eval { store(\*STDOUT, 'unused-storable-test-file'); 1 };
ok(!$stored, 'Storable rejects GLOB references');
like($@, qr/Can't store GLOB items/, 'Storable reports its GLOB error directly');

done_testing;
