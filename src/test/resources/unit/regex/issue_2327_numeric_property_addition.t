use strict;
use warnings;
use Test::More tests => 6;

sub IsAddedCodePoints {
    return "+00A0\n+0100 0102\n+utf8::ASCII\n-0041\n";
}

my $property = qr/\A\p{IsAddedCodePoints}\z/;
like("\x{00a0}", $property, 'a hex addition contributes one code point');
like("\x{0100}", $property, 'the first endpoint of a hex range is included');
like("\x{0102}", $property, 'the last endpoint of a hex range is included');
unlike("\x{0103}", $property, 'the code point after a range is excluded');
like('B', $property, 'a named property still contributes its code points');
unlike('A', $property, 'a hex subtraction removes a code point from a named addition');
