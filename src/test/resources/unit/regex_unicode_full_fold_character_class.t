use strict;
use warnings;
use utf8;
use Unicode::UCD ();
use Test::More;

my $version = Unicode::UCD::UnicodeVersion();
my ($major) = $version =~ /\A(\d+)/;
if (!$major || $major < 18) {
    plan skip_all => "U+1DF95 full fold requires Unicode 18; Perl provides $version";
}

my $ligature = "\x{1DF95}";
like(':ss:', qr/^:[\x{1DF95}_]:$/ui,
    'Unicode 18 multi-character full fold matches from a character class');
like(":$ligature:", qr/^:ss:$/ui,
    'literal full fold matches the Unicode 18 class source');
like(':_:', qr/^:[\x{1DF95}_]:$/ui,
    'the ASCII member remains available beside the full-fold class member');
like(':ſſ:', qr/^:[\x{1DF95}_]:$/ui,
    'the class full fold accepts long-s components');
unlike(':sx:', qr/^:[\x{1DF95}_]:$/ui,
    'a partial full-fold sequence does not match the class');

my $ascii_strict_backref = qr/(?aa:^($ligature)\1$)/i;
ok(("\x{00DF}$ligature" =~ $ascii_strict_backref),
    'ASCII-strict backreference matches non-ASCII full-fold peers');
my $unicode_backref = qr/(?u:^(\x{017F}\x{017F})\1$)/i;
ok(("$ligature\x{017F}\x{017F}" =~ $unicode_backref),
    'Unicode backreference compares folded long-s sequences');
my $literal_backref = qr/(?u:^(ss)\1$)/i;
ok(("$ligature$ligature" =~ $literal_backref),
    'literal ASCII full-fold backreference matches two Unicode 18 sources');

done_testing;
