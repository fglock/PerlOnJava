use strict;
use warnings;
use Test::More tests => 5;

# A CORE:: builtin installed into a glob before any other reference to it
# must be callable through the glob, as an rvalue and as an lvalue.
no strict 'refs';
*mylength = \&CORE::length;
*myuc     = \&CORE::uc;
*myvec    = \&CORE::vec;
use strict 'refs';

ok(defined &mylength, 'glob alias of CORE::length is defined');
is(mylength('abcd'), 4, 'CORE::length called through a glob alias');
is(&myuc('abc'), 'ABC', 'CORE::uc called with & through a glob alias');

my $bits = '';
myvec($bits, 0, 8) = 65;
is($bits, 'A', 'CORE::vec glob alias is an lvalue');
is(\&mylength, \&CORE::length, 'glob alias refers to the CORE::length CV');
