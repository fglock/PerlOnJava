use strict;
use warnings;
use Test::More;

my $path = $INC{'strict.pm'};
ok(defined $path, 'strict.pm has an %INC entry');

my $loaded = do $path;
ok($loaded, 'do loads a module through its %INC path') or diag($@ || $!);

done_testing();
