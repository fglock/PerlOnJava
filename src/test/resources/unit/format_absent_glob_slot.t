use strict;
use warnings;
use Data::Dumper ();
use Scalar::Util qw(refaddr reftype);
use Test::More;

format SetFormat =
defined
.
my $format = *SetFormat{FORMAT};
is(ref($format), 'FORMAT', 'a defined slot yields a FORMAT reference');
{
    local *SetFormat;
    my $absent = *SetFormat{FORMAT};
    ok(!defined $absent, 'an empty localized FORMAT slot yields undef');
    is(ref($absent), '', 'an empty FORMAT slot does not identify a reference');
    ok(!defined reftype($absent), 'an empty FORMAT slot has no referent type');
    ok(!defined refaddr($absent), 'an empty FORMAT slot has no referent identity');
    is(Data::Dumper->new([$absent])->Terse(1)->Dump, "undef\n",
        'a serializer sees an ordinary undefined scalar');
}
is(refaddr(*SetFormat{FORMAT}), refaddr($format), 'the defined slot returns after localization');

done_testing;
