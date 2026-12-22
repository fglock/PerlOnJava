use strict;
use warnings;
no warnings 'redefine';
use feature 'postderef';
use Test::More;

{
    format STDERR =
.
    my $ref;
    foreach $ref (*STDOUT{IO}, *STDERR{FORMAT}) {
        eval q{ $ref->$* };
        like($@, qr/Not a SCALAR reference/, 'reject scalar dereference');
        eval q{ $ref->@* };
        like($@, qr/Not an ARRAY reference/, 'reject array dereference');
        eval q{ $ref->%* };
        like($@, qr/Not a HASH reference/, 'reject hash dereference');
        eval q{ $ref->() };
        like($@, qr/Not a CODE reference/, 'reject code dereference');
    }

    $ref = *STDERR{FORMAT};
    eval q{ $ref->** };
    like($@, qr/Not a GLOB reference/, 'reject format glob dereference');

    $ref = *STDOUT{IO};
    eval q{ $ref->** };
    is($@, '', 'PVIO remains acceptable as a glob reference');
    is($ref, eval q{ $ref->*{IO} }, 'PVIO glob dereference retains its IO slot');
}

done_testing;
