use strict;
use warnings;
use Test::More;

sub packed_index {
    my ($w0, $w1, $w2, $w3, $bit) = @_;
    return (($w0 >> $bit) & 15) |
           ((($w1 >> $bit) & 15) << 4) |
           ((($w2 >> $bit) & 15) << 8) |
           ((($w3 >> $bit) & 15) << 12);
}

sub packed_index_reference {
    my ($w0, $w1, $w2, $w3, $bit) = @_;
    my $r0 = ($w0 >> $bit) & 15;
    my $r1 = ($w1 >> $bit) & 15;
    my $r2 = ($w2 >> $bit) & 15;
    my $r3 = ($w3 >> $bit) & 15;
    return $r0 | ($r1 << 4) | ($r2 << 8) | ($r3 << 12);
}

my @words = (81985529216486895, ~0, 18364758544493064720, 9223372036854775809);
for my $bit (0, 4, 28, 60) {
    is(packed_index(@words, $bit), packed_index_reference(@words, $bit),
        "four-row packed index at bit $bit preserves unsigned word shifts");
}

sub shifted_word {
    my ($value, $shift) = @_;
    return ($value >> $shift) | (($value << $shift) & 255);
}
is(shifted_word(~0, 1), (~0 >> 1) | ((~0 << 1) & 255),
    'bounded shift expression handles a high-bit unsigned word');
is(shifted_word(5, -1), (5 >> -1) | ((5 << -1) & 255),
    'negative shift count uses Perl direction reversal');
is(shifted_word(5, 64), (5 >> 64) | ((5 << 64) & 255),
    'oversized shift count uses Perl zero result');
is(shifted_word('12', 2), ('12' >> 2) | (('12' << 2) & 255),
    'non-integer operands retain regular shift semantics');

sub single_operator_assignment {
    my ($value) = @_;
    $value = $value + 1;
    return $value;
}
is(single_operator_assignment(41), 42,
    'single-operator lexical assignment preserves arithmetic result');

sub single_shift_assignment {
    my ($value) = @_;
    $value = $value << 1;
    return $value;
}
is(single_shift_assignment(7), 14,
    'single-operator lexical assignment preserves word shift result');

done_testing();
