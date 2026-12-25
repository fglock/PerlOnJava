use strict;
use warnings;
use Test::More;
use FindBin '$Bin';
use lib "$Bin/fixtures";
use Issue2450::InitClosure;

is(Issue2450::InitClosure::after(), 2,
    'an INIT block after CV creation updates the captured lexical');
is(Issue2450::InitClosure::before(), 4,
    'an earlier INIT declaration still keeps the captured lexical live');
is(Issue2450::InitClosure::shadowed(), 5,
    'an INIT block with a shadowing declaration leaves the outer lexical alone');

done_testing;
