use strict;
use warnings;
use Test::More tests => 5;

my %options = (present => 1);
Internals::SvREADONLY(%options, 1);

is($options{present}, 1, 'existing key remains readable');
eval { my $missing = $options{missing}; 1 };
like($@, qr/Attempt to access disallowed key 'missing' in a restricted hash/,
    'reading an absent key reports the restricted key');
eval { $options{missing} = 2; 1 };
like($@, qr/Attempt to access disallowed key 'missing' in a restricted hash/,
    'adding an absent key reports the restricted key');
is(scalar(keys %options), 1, 'rejected insertion leaves the hash unchanged');

Internals::SvREADONLY(%options, 0);
$options{new_key} = 3;
is($options{new_key}, 3, 'clearing readonly restores unrestricted keys');
