use strict;
use warnings;
use Test::More;
use Unicode::UCD ();

# U+1DF95 (LATIN SMALL LIGATURE LONG S WITH DESCENDER S) folds to "ss" and is
# a simple-fold sibling of U+00DF and U+1E9E as of Unicode 18.
my ($unicode_major) = Unicode::UCD::UnicodeVersion() =~ /^(\d+)/;
plan skip_all => "Perl lacks Unicode 18 case folding (Unicode $unicode_major)"
    if $unicode_major < 18;

my $lig = "\x{1DF95}";
my $sharp_s = "\x{DF}";
my $cap_sharp_s = "\x{1E9E}";

# The same operations on both backends: literal, class, quantified, /u, /aa.
ok("ss" =~ /\x{1DF95}/i, 'ss matches the ligature literal under /i');
ok("SS" =~ /\x{1DF95}/i, 'SS matches the ligature literal under /i');
ok("Ss" =~ /(?u)\x{1DF95}/i, 'Ss matches the ligature literal under /iu');
ok($lig =~ /ss/i, 'ligature matches ss literal under /i');
ok($lig =~ /SS/i, 'ligature matches SS literal under /i');
ok("xss" =~ /x\x{1DF95}\z/i, 'ligature literal is found after a prefix');
ok(("a${lig}b") =~ /^a(?:ss)b$/i, 'ligature in subject matches ss in the middle');
ok("ss" =~ /[\x{1DF95}]/i, 'ss matches a class containing the ligature');
ok($lig =~ /[\x{1DF95}]/i, 'ligature matches its own class');
ok($lig !~ /^s{2}$/i, "a quantified s does not match across a multi-character fold (as in Perl)");

ok($sharp_s =~ /\x{1DF95}/i, 'sharp s matches the ligature (simple fold)');
ok($lig =~ /\x{DF}/i, 'ligature matches sharp s (simple fold)');
ok($cap_sharp_s =~ /\x{1DF95}/i, 'capital sharp s matches the ligature');
ok($lig =~ /\x{1E9E}/i, 'ligature matches capital sharp s');

ok("$sharp_s$lig" =~ qr/(?aa:^(\x{1DF95})\1$)/i,
    '/aa backreference folds sharp s and the ligature to the same text');
ok("$lig$lig" =~ qr/(?aa:^(\x{1DF95})\1$)/i, 'backreference to the ligature itself');
ok("$lig$sharp_s" =~ qr/(?aa:^(\x{DF})\1$)/i, 'backreference from sharp s to the ligature');

# Negative controls.
ok("s" !~ /\x{1DF95}/i, 'a single s does not match the ligature');
ok("sx" !~ /^\x{1DF95}$/i, "sx does not match the ligature anchored");
ok($lig !~ /^s$/i, 'ligature does not match one s');
ok("st" !~ /\x{1DF95}/i, 'a different second letter does not match');
ok("ss" !~ /\x{1DF95}/, 'no match without /i');
ok($lig !~ /ss/, 'no match in the other direction without /i');

# Nearby control: an older multi-character fold is unchanged.
ok("ss" =~ /\x{1E9E}/i, 'capital sharp s still matches ss');
ok($cap_sharp_s =~ /ss/i, 'ss still matches capital sharp s');
ok("\x{FB05}" =~ /\x{FB06}/i, 'long s t ligature still folds to st ligature');
ok("st" =~ /\x{FB06}/i, 'st still matches the st ligature');

# Other simple folds added by Unicode 18.
ok("\x{1DF41}" =~ /\x{1DF40}/i, 'U+1DF41 matches U+1DF40');
ok("\x{1DF40}" =~ /\x{1DF41}/i, 'U+1DF40 matches U+1DF41');
ok("\x{1DF41}" =~ /[\x{1DF40}]/i, 'U+1DF41 matches a class with U+1DF40');
ok("\x{A7DD}" =~ /\x{277}/i, 'U+A7DD matches U+0277');
ok("\x{277}" =~ /\x{A7DD}/i, 'U+0277 matches U+A7DD');
ok("\x{1DF40}" !~ /\x{1DF42}/i, 'unrelated neighbor does not match');

done_testing;
