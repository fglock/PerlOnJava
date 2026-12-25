use strict;
use warnings;
use Test::More;
use Config;

ok(defined($Config{archlib}) && length($Config{archlib}),
    'the architecture library path is exposed through Config');
is($Config{archlib}, $Config{archlibexp},
    'archlib matches its expanded value on this installation');

done_testing;
