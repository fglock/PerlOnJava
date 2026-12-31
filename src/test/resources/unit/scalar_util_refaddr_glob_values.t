use strict;
use warnings;
use Scalar::Util qw(refaddr reftype);
use Test::More;

my $bare = *main::RefaddrGlob;
ok(!defined refaddr(*main::RefaddrGlob), 'a bare typeglob has no reference address');
ok(!defined refaddr($bare), 'a scalar containing a bare glob has no reference address');
ok(!defined refaddr('*main::RefaddrGlob'), 'a glob-like string has no reference address');

my $glob_reference = \*main::RefaddrGlob;
is(reftype($glob_reference), 'GLOB', 'a typeglob reference retains its reftype');
my $address = refaddr($glob_reference);
ok($address, 'a typeglob reference has an address');
is(refaddr(\*main::RefaddrGlob), $address, 'references to the same glob have the same address');

{
    local *main::RefaddrGlob;
    ok(!defined refaddr(*main::RefaddrGlob), 'a localized bare glob has no reference address');
}

my $io = *STDOUT{IO};
is(reftype($io), 'IO', 'a glob IO slot supplies an IO reference');
ok(refaddr($io), 'the IO reference has an address');
is(refaddr(*STDOUT{IO}), refaddr($io), 'repeated access to an IO slot has stable identity');

done_testing;
