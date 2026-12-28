use strict;
use warnings;
use Test::More;
use POSIX qw(LC_CTYPE setlocale);
use locale;

my $original = setlocale(LC_CTYPE);
my $cp1251 = setlocale(LC_CTYPE, 'ru_RU.CP1251');
plan skip_all => 'ru_RU.CP1251 locale is unavailable' unless defined $cp1251;

my $input = pack('C*', 0xd7, 0xe5, 0xf0, 0xed, 0xee, 0xe2, 0xe0);
my $rebuilt = '';
while ($input =~ /([\w])(\w*)(\W*)/g) {
    $rebuilt .= $1 . $2 . $3;
}
is(unpack('H*', $rebuilt), unpack('H*', $input),
    'locale word matching retains a leading CP1251 Cyrillic byte');

setlocale(LC_CTYPE, $original) if defined $original;
done_testing;
