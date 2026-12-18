use strict;
use warnings;
use Test::More;

# Small integer expressions (+ - * & | ^ over scalar variables and integer
# literals) must give Perl's results for every operand kind, including values
# that leave the native 32-bit integer range.

sub calc { my ($a, $b, $c) = @_; my $r = (($a * 3) + $b) & $c; return $r; }
sub mix  { my ($a, $b) = @_; return ($a - $b) * ($a + $b); }
sub bits { my ($a, $b) = @_; return ($a | $b) ^ ($a & 255); }

is(calc(5, 7, 0x7FFFFFFF), 22, 'plain integers');
is(calc(-5, 2, 0xFF), 243, 'negative intermediate under & is unsigned');
is(calc(2**31, 1, 2**40 - 1), 6442450945, 'operand beyond 32 bits');
is(calc(1_000_000_000, 0, 2**62), 0, 'overflowing intermediate under & stays exact');
is(mix(2147483653, 3), 4611686039902224400, 'large operands');
is(mix(1.5, 0.5), 2, 'floating-point operands');
is(mix("12", "3"), 135, 'numeric strings');
is(mix(-3, -4), -7, 'negative operands');
is(mix(2147483647, -2147483648), (2147483647 + 2147483648) * -1, 'int range edges');
is(bits(-1, 0), 18446744073709551615 ^ 255, 'negative bitwise operand is unsigned');
{
    my $u = ~0;
    my $r = ($u & 255) + 1;
    is($r, 256, 'unsigned word operand under &');
    $r = ($u + 0) * 1;
    is($r, 18446744073709551615 * 1, 'unsigned word operand under arithmetic');
    my $max = 9223372036854775807;
    $r = ($max + 1) - 1;
    is($r, 9223372036854775807, 'signed overflow becomes unsigned, as in Perl');
    $r = ($max * 2) + 0;
    is($r, 9223372036854775807 * 2, 'multiplication overflow');
    my $min = -9223372036854775807;
    $r = ($min - 1) - 1;
    is($r, -9223372036854775807 - 2, 'subtraction overflow');
    my $h = 3037000500;
    $r = ($h * $h) + 0;
    is($r, 3037000500 * 3037000500, 'product just beyond 2**63');
}
{
    my ($w, $m, $n) = (~0 ^ 5, 9223372036854775807, -2);
    my $r = (~$w) & ($m | 1);
    is($r, 5, 'complement of an unsigned word');
    $r = ($w & $n) ^ 1;
    is($r, (18446744073709551610 & 18446744073709551614) ^ 1, 'negative IV is its unsigned cast');
    $r = ($n | 0) & ~0;
    is($r, 18446744073709551614, 'high-bit word result is unsigned');
    my $hi = (~5) & (~6);
    is($hi, ~7, 'high-bit word assigned to a lexical');
    my @a = (0);
    $a[0] = (~5) & ($m | $n);
    is($a[0], 18446744073709551610, 'high-bit word stored in an array element');
    $r = (($w & 255) + 1) * 2;
    is($r, 502, 'word result feeding arithmetic');
    $r = (($n & ~0) + 1) - 1;
    is($r, 18446744073709551614, 'high-bit word feeding arithmetic');
    $r = ($w + 0) * 1;
    is($r, 18446744073709551610 * 1, 'unsigned variable as arithmetic operand');
}
is(bits(12, 10), (12 | 10) ^ 12, 'small bitwise');
is(bits("12", "10"), "12" | "10" ^ ("12" & 255), 'string operands use string bitwise');

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    my ($x, $y) = (undef, 4);
    my $r = ($x * 2) + $y;
    is($r, 4, 'undef operand');
    is(scalar(@warnings), 1, 'undef operand warns once');
    like($warnings[0] // '', qr/uninitialized value \$x in multiplication/, 'warning names the variable');
}

{
    package CountFetch;
    sub TIESCALAR { my ($c, $v) = @_; my $n = 0; bless { v => $v, n => \$n }, $c }
    sub FETCH { my $s = shift; ${ $s->{n} }++; $s->{v} }
    sub STORE { $_[0]{v} = $_[1] }
    package main;
    tie my $t, 'CountFetch', 6;
    my $obj = tied $t;
    my $r = ($t * 2) + 1;
    is($r, 13, 'tied operand');
    is(${ $obj->{n} }, 1, 'tied operand fetched once');
}

{
    package Num;
    use overload '*' => sub { Num->new($_[0]{v} * (ref $_[1] ? $_[1]{v} : $_[1]) * 10) },
                 '+' => sub { Num->new($_[0]{v} + (ref $_[1] ? $_[1]{v} : $_[1])) },
                 '0+' => sub { $_[0]{v} }, fallback => 1;
    sub new { bless { v => $_[1] }, $_[0] }
    package main;
    my $o = Num->new(2);
    my $r = ($o * 3) + 1;
    is(ref $r, 'Num', 'overloaded operand dispatches');
    is($r->{v}, 61, 'overloaded result');
}

{
    my $sum = 0;
    for my $i (1 .. 10) { $sum = ($sum * 2 + $i) & 1023; }
    is($sum, ((((((((((0*2+1)*2+2)*2+3)*2+4)*2+5)*2+6)*2+7)*2+8)*2+9)*2+10) & 1023, 'loop over read-only range values');
    our $G = 1;
    for my $i (1 .. 5) { $G = ($G + ($i & 3)) * 2 - 1; }
    is($G, 91, 'package variable target and operand');
    my $acc = 7;
    $acc = ($acc * $acc) - ($acc + 1);
    is($acc, 41, 'variable used more than once');
    my $big = 46341;
    $big = ($big * $big) + 0;
    is($big, 2147488281, 'result beyond 32 bits is exact');
    my ($p, $q) = (3, 4);
    my $chain = ($p = ($q * 5) + 1);
    is("$p $chain", "21 21", 'assignment value');
    my $ref = \my $cell;
    $cell = 5;
    $cell = ($cell + 2) * 3;
    is($$ref, 21, 'assignment updates the referenced cell');
    my $s = "abc";
    $s = ($p * 2) + $q;
    is($s, 46, 'string target becomes the integer result');
}

done_testing;
