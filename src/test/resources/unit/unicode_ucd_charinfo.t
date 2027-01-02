use strict;
use warnings;
use Test::More;
use Unicode::UCD qw(charinfo);

{
    my $info = charinfo(65);
    is(ref($info), 'HASH', 'charinfo(65) returns hashref');
    is($info->{code}, '0041', 'code for 65');
    is($info->{name}, 'LATIN CAPITAL LETTER A', 'name for 65');
    is($info->{category}, 'Lu', 'category for 65');
    is($info->{combining}, 0, 'combining for 65');
    is($info->{bidi}, 'L', 'bidi for 65');
    is($info->{lower}, '0061', 'lower for 65');
    is($info->{upper}, '', 'upper for 65');
    is($info->{title}, '', 'title for 65');
    is($info->{mirrored}, 'N', 'mirrored for 65');
    is($info->{block}, 'Basic Latin', 'block for 65');
    is($info->{script}, 'Latin', 'script for 65');
    is($info->{decimal}, '', 'decimal for 65');
    is($info->{digit}, '', 'digit for 65');
    is($info->{numeric}, '', 'numeric for 65');
    is($info->{decomposition}, '', 'decomposition for 65');
}

{
    my $hex_info = charinfo('0x41');
    is($hex_info->{name}, 'LATIN CAPITAL LETTER A', 'charinfo("0x41")');

    my $u_info = charinfo('U+0061');
    is($u_info->{name}, 'LATIN SMALL LETTER A', 'charinfo("U+0061")');
    is($u_info->{upper}, '0041', 'upper for U+0061');
    is($u_info->{title}, '0041', 'title for U+0061');

    my $bare_hex = charinfo('0041');
    is($bare_hex->{name}, 'LATIN CAPITAL LETTER A', 'charinfo("0041")');
}

{
    my $digit = charinfo(0x0665);
    is($digit->{name}, 'ARABIC-INDIC DIGIT FIVE', 'Arabic-Indic digit name');
    is($digit->{category}, 'Nd', 'Arabic-Indic digit category');
    is($digit->{bidi}, 'AN', 'Arabic-Indic digit bidi');
    is($digit->{decimal}, 5, 'Arabic-Indic digit decimal');
    is($digit->{digit}, 5, 'Arabic-Indic digit digit');
    is($digit->{numeric}, 5, 'Arabic-Indic digit numeric');
    is($digit->{script}, 'Arabic', 'Arabic-Indic digit script');
}

{
    my $frac = charinfo(0x2155);
    is($frac->{name}, 'VULGAR FRACTION ONE FIFTH', 'fraction name');
    is($frac->{category}, 'No', 'fraction category');
    is($frac->{decimal}, '', 'fraction decimal is empty');
    is($frac->{digit}, '', 'fraction digit is empty');
    is($frac->{numeric}, '1/5', 'fraction numeric is 1/5');
    is($frac->{decomposition}, '<fraction> 0031 2044 0035', 'fraction decomposition');
}

{
    my $paren = charinfo(0x0028);
    is($paren->{mirrored}, 'Y', 'LEFT PARENTHESIS is mirrored');
    is($paren->{category}, 'Ps', 'LEFT PARENTHESIS category');

    my $comb = charinfo(0x0301);
    is($comb->{combining}, 230, 'COMBINING ACUTE ACCENT combining class 230');
    is($comb->{script}, 'Inherited', 'COMBINING ACUTE ACCENT script Inherited');
}

{
    my $ctrl = charinfo(0);
    is($ctrl->{name}, '<control>', 'NUL name is <control>');
    is($ctrl->{category}, 'Cc', 'NUL category is Cc');

    is(charinfo(0x0378), undef, 'unassigned code point returns undef');
    my $surr = charinfo(0xD800);
    is($surr->{category}, 'Cs', 'surrogate code point has category Cs');
    is(charinfo(0x110000), undef, 'out-of-range code point returns undef');
}

done_testing();
