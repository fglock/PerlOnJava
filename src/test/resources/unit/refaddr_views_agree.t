use strict;
use warnings;
use Test::More;
use Scalar::Util ();
use builtin ();
no warnings qw(experimental::builtin portable overflow);

# Every view of a reference's address must agree: Scalar::Util::refaddr,
# builtin::refaddr, numeric coercion, and the hex digits in stringification.
my $scalar = 42;
my @cases = (
    [ scalar => \$scalar ],
    [ array  => [1, 2] ],
    [ hash   => { a => 1 } ],
    [ code   => sub { 1 } ],
    [ object => bless({}, 'Some::Class') ],
    [ glob   => \*STDOUT ],
);

for my $case (@cases) {
    my ($name, $ref) = @$case;
    my $su = Scalar::Util::refaddr($ref);
    is(builtin::refaddr($ref), $su, "$name: builtin::refaddr matches Scalar::Util::refaddr");
    is($ref + 0, $su, "$name: numeric coercion matches refaddr");
    my ($hex) = "$ref" =~ /\(0x([[:xdigit:]]+)\)$/;
    ok(defined $hex, "$name: stringification has an address");
    SKIP: {
        skip "no address in stringification", 1 unless defined $hex;
        is(hex($hex), $su, "$name: stringified address matches refaddr");
    }
}

done_testing;
