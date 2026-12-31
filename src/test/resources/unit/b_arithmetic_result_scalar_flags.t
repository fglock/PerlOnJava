use strict;
use warnings;
use B ();
use Test::More;

my $string_flags = B::SVf_POK() | B::SVp_POK();
my $numeric_flags = B::SVp_IOK() | B::SVp_NOK();

my $text = '1';
my $left_zero = 0 + $text;
my $right_zero = $text + 0;
my $product = $text * 1;
my $fraction = '1.5' + 0;

for my $case (
    ['0 + string', \$left_zero],
    ['string + 0', \$right_zero],
    ['string * 1', \$product],
    ['string + 0 with a fraction', \$fraction],
) {
    my ($name, $ref) = @$case;
    my $flags = B::svref_2object($ref)->FLAGS;
    ok($flags & $numeric_flags, "$name result has numeric flags");
    ok(!($flags & $string_flags), "$name result has no string flags");
}

is("$left_zero", '1', 'arithmetic result still stringifies');
done_testing;
