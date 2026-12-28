use strict;
use warnings;
use Test::More;

{
    package ConstantCallFixture;
    sub named() { 2 }
    sub regular { 11 }
}
use constant fixture_constant => 7;

sub compiled_bare { ConstantCallFixture::named }
sub compiled_parentheses { ConstantCallFixture::named() }
sub compiled_pragma { fixture_constant }
sub compiled_regular { ConstantCallFixture::regular() }

{
    no warnings qw(redefine prototype);
    *ConstantCallFixture::named = sub { 3 };
    *fixture_constant = sub { 8 };
    *ConstantCallFixture::regular = sub { 12 };
}

is(compiled_bare(), 2, 'a bare direct constant call has the compile-time value');
is(compiled_parentheses(), 2, 'an explicit direct constant call has the compile-time value');
is(compiled_pragma(), 7, 'a constant installed by a pragma remains folded');
is((\&ConstantCallFixture::named)->(), 3, 'a fresh code reference reads the replacement slot');
is(eval q{ ConstantCallFixture::named() }, 3, 'a later compilation sees the replacement');

is(compiled_regular(), 12, 'an ordinary direct call sees the replacement');

{
    no warnings qw(redefine prototype);
    local *ConstantCallFixture::named = sub { 4 };
    is(compiled_bare(), 2, 'the compile-time constant also survives localizing its typeglob');
    is((\&ConstantCallFixture::named)->(), 4, 'a code reference observes the localized slot');
}

done_testing();
