use strict;
use warnings;
use Test::More tests => 8;

ok('ssp' !~ /^\p{IsUpper}\p{IsLower}$/,
    'Unicode upper and lower properties reject a lowercase sequence');
ok('ssp' !~ /^\p{Uppercase}\p{Lowercase}$/,
    'Unicode binary upper and lower properties reject a lowercase sequence');
ok('ssp' !~ /^\p{Lu}\p{Ll}$/,
    'Unicode letter categories reject a lowercase sequence in uppercase position');
ok('ssp' !~ /^(?i:\p{IsUpper}\p{IsLower})$/,
    'case-insensitive property classes do not use multi-character folds');
ok('pa' =~ /^(?i:\p{IsUpper}\p{IsLower})$/,
    'case-insensitive property classes retain single-character folds');
my $sharp_s = chr 0x00DF;
ok(($sharp_s . 'p') =~ /^(?i:\p{IsUpper}\p{IsLower})$/,
    'case-insensitive upper property keeps one-code-point fold equivalents');

my @parts = split /(?=\p{IsUpper}\p{IsLower})/, 'Passport';
is_deeply(\@parts, ['Passport'],
    'zero-width lookahead at the start does not split the string');

my @limited = split /(?=\p{IsUpper}\p{IsLower})/, 'Passport', 2;
is_deeply(\@limited, ['Passport'],
    'initial zero-width lookahead does not consume a split limit slot');
