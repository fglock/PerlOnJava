use strict;
use warnings;
use Test::More;
use threads;
use threads::shared qw(share is_shared);

my $array_ref;
share(@{$array_ref});
ok(is_shared($array_ref), 'share materializes and shares an undefined array reference');
is_deeply($array_ref, [], 'newly shared array starts empty');
push @{$array_ref}, 'shared';
is($array_ref->[0], 'shared', 'shared array accepts values after materialization');

my $hash_ref;
share(%{$hash_ref});
ok(is_shared($hash_ref), 'neighboring undefined hash reference remains shareable');

my $scalar_ref;
share(${$scalar_ref});
ok(is_shared($scalar_ref), 'neighboring undefined scalar reference remains shareable');

done_testing();
