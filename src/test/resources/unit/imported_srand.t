use strict;
use warnings;
use Test::More;

{
    package SeedExporter;
    sub srand { return 1000 + $_[0] }
    sub import {
        my $caller = caller;
        no strict 'refs';
        *{"${caller}::srand"} = \&srand;
    }
}

BEGIN { SeedExporter->import }

CORE::srand(42);
my $expected = CORE::rand();
CORE::srand(42);
is(srand(7), 1007, 'a compile-time imported srand shadows the builtin');
is(CORE::rand(), $expected, 'explicit CORE srand still seeds the builtin');
done_testing;
