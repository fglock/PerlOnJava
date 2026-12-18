use strict;
use warnings;
use Test::More;

my $undefined;
my $undefined_result = $undefined & 3;
is($undefined_result, 0, 'an initially undefined lexical keeps numeric coercion');

my $word = 0x8000000000000000;
my $word_sum = $word + 1;
is("$word_sum", '9223372036854775809',
    'a high-bit word used in arithmetic keeps unsigned promotion');

my $negative_shift = 3 << -1;
my $large_shift = 3 >> 64;
is($negative_shift, 1, 'a negative shift count uses Perl shift semantics');
is($large_shift, 0, 'a shift count of 64 uses Perl shift semantics');

{
    use integer;
    my $signed = -1 | 0;
    is($signed, -1, 'use integer preserves signed bitwise behavior');
}

my @grid = ('4', 2.5, []);
my $string_result = $grid[0] & 3;
my $float_result = $grid[1] & 3;
my $reference_result = $grid[2] & 3;
is($string_result, 0, 'string array elements keep the regular bitwise path');
is($float_result, 2, 'floating array elements keep the regular bitwise path');
is($reference_result, 0, 'reference array elements keep the regular bitwise path');

{
    package Local::IntegerOnlyGuardTie;
    sub TIESCALAR { bless {}, shift }
    sub FETCH { 5 }
    sub STORE { }
}
tie my $tied, 'Local::IntegerOnlyGuardTie';
is($tied & 3, 1, 'tied scalar reads keep the regular bitwise path');

done_testing();
