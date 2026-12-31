use strict;
use warnings;
use Test::More;
use Unicode::UCD qw(casefold);

my $upper_a = casefold(ord('A'));
is(ref($upper_a), 'HASH', 'casefold(ord("A")) returns a hashref');
is($upper_a->{code}, '0041', 'code is 0041');
is($upper_a->{status}, 'C', 'status is C');
is($upper_a->{simple}, '0061', 'simple is 0061');
is($upper_a->{full}, '0061', 'full is 0061');
is($upper_a->{mapping}, '0061', 'mapping is 0061');
ok(exists $upper_a->{turkic}, 'turkic key exists');

is(casefold(ord('a')), undef, 'self-folding codepoint returns undef');

my $sharp_s = casefold(0x00DF);
is(ref($sharp_s), 'HASH', 'casefold(0x00DF) returns a hashref');
is($sharp_s->{code}, '00DF', '00DF code');
is($sharp_s->{status}, 'F', '00DF status is F');
is($sharp_s->{simple}, '', '00DF simple is empty');
is($sharp_s->{full}, '0073 0073', '00DF full is 0073 0073');
is($sharp_s->{mapping}, '0073 0073', '00DF mapping is 0073 0073');

my $hex_in = casefold('0041');
is($hex_in->{full}, '0061', 'hex string input "0041" works');

my $u_in = casefold('U+0041');
is($u_in->{full}, '0061', 'U+0041 input works');

eval { casefold('not_a_codepoint') };
like($@, qr/unknown code/, 'invalid codepoint croaks with unknown code');

done_testing();
