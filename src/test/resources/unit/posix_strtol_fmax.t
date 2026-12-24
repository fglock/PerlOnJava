use strict;
use warnings;
use Test::More;
use POSIX qw(strtol fmax fmin);

is(fmax(1, 2), 2, 'fmax returns the greater operand');
is(fmax(-4, -2), -2, 'fmax handles negative operands');
is(fmin(1, 2), 1, 'fmin returns the lesser operand');
is(fmin(-4, -2), -4, 'fmin handles negative operands');

my ($hex_value, $hex_unparsed) = strtol('  -0x2a tail', 0);
is($hex_value, -42, 'strtol detects a signed hexadecimal value with base zero');
is($hex_unparsed, 5, 'strtol reports the remaining character count');

my ($hex_base_value, $hex_base_unparsed) = strtol('0x2a tail', 16);
is($hex_base_value, 42, 'strtol accepts hexadecimal with an explicit base');
is($hex_base_unparsed, 5, 'strtol counts characters after explicit hexadecimal parsing');

my ($octal_value, $octal_unparsed) = strtol('077x', 0);
is($octal_value, 63, 'strtol detects octal with base zero');
is($octal_unparsed, 1, 'strtol reports one remaining character');

my ($no_digits, $no_digits_unparsed) = strtol('  tail', 10);
is($no_digits, 0, 'strtol returns zero when no digits are parsed');
is($no_digits_unparsed, 6, 'strtol reports the full input when no digits are parsed');

my ($decimal_value, $decimal_unparsed) = strtol('42 tail', 10);
is($decimal_value, 42, 'strtol parses an explicit decimal base');
is($decimal_unparsed, 5, 'strtol counts characters after decimal parsing');

done_testing();
