use strict;
use warnings;
use B ();
use Scalar::Util qw(dualvar);
use Test::More;

my @cases = (
    ['integer dualvar', dualvar(42, 'forty-two'), B::SVf_IOK() | B::SVp_IOK()],
    ['float dualvar', dualvar(1.25, 'one and a quarter'), B::SVf_NOK() | B::SVp_NOK()],
    ['dualvar with an empty string', dualvar(0, ''), B::SVf_IOK() | B::SVp_IOK()],
);
my $string_flags = B::SVf_POK() | B::SVp_POK();
my $numeric_flags = B::SVf_IOK() | B::SVp_IOK() | B::SVf_NOK() | B::SVp_NOK();
for my $case (@cases) {
    my ($description, $value, $expected_numeric) = @$case;
    my $flags = B::svref_2object(\$value)->FLAGS;
    is($flags & $numeric_flags, $expected_numeric, "$description has the corresponding numeric flags");
    is($flags & $string_flags, $string_flags, "$description also has both string flags");
}
my $ordinary_string = 'plain';
my $ordinary_integer = 17;
is(B::svref_2object(\$ordinary_string)->FLAGS & $numeric_flags, 0, 'an uncoerced plain string has no numeric flags');
is(B::svref_2object(\$ordinary_integer)->FLAGS & $string_flags, 0, 'an uncoerced plain integer has no string flags');
done_testing;
