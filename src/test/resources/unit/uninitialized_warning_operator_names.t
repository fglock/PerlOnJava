use strict;
use warnings;
use Test::More;

# "Use of uninitialized value" warnings name the undefined operand (scalar,
# array element or hash element) and use Perl's description of the operator.

my @warnings;
local $SIG{__WARN__} = sub { push @warnings, $_[0] };

sub warnings_from {
    my ($code) = @_;
    @warnings = ();
    $code->();
    my @got = map { my $m = $_; $m =~ s/ at \S+ line \d+\.\n\z//; $m } @warnings;
    @warnings = ();
    return @got;
}

sub warns_exactly {
    my ($label, $code, $expected) = @_;
    my @got = warnings_from($code);
    is_deeply(\@got, ["Use of uninitialized value $expected"], $label);
}

my ($u, @a, %h);
our (@ga, %gh, $gs);
my $x;

warns_exactly('left bitshift', sub { $x = $u << 1 }, '$u in left bitshift (<<)');
warns_exactly('right bitshift', sub { $x = $u >> 1 }, '$u in right bitshift (>>)');
warns_exactly('bitwise and', sub { $x = $u & 1 }, '$u in bitwise and (&)');
warns_exactly('bitwise or', sub { $x = $u | 1 }, '$u in bitwise or (|)');
warns_exactly('bitwise xor', sub { $x = $u ^ 1 }, '$u in bitwise xor (^)');
warns_exactly('repeat', sub { $x = $u x 2 }, '$u in repeat (x)');
warns_exactly("1's complement", sub { $x = ~$u }, q{$u in 1's complement (~)});
warns_exactly('numeric eq', sub { $x = $u == 1 }, '$u in numeric eq (==)');
warns_exactly('numeric ne', sub { $x = $u != 1 }, '$u in numeric ne (!=)');
warns_exactly('numeric lt', sub { $x = $u < 1 }, '$u in numeric lt (<)');
warns_exactly('numeric le', sub { $x = $u <= 1 }, '$u in numeric le (<=)');
warns_exactly('numeric gt', sub { $x = $u > 1 }, '$u in numeric gt (>)');
warns_exactly('numeric ge', sub { $x = $u >= 1 }, '$u in numeric ge (>=)');
warns_exactly('string eq', sub { $x = $u eq 'a' }, '$u in string eq');
warns_exactly('string ne', sub { $x = $u ne 'a' }, '$u in string ne');
warns_exactly('string lt', sub { $x = $u lt 'a' }, '$u in string lt');
warns_exactly('string le', sub { $x = $u le 'a' }, '$u in string le');
warns_exactly('string gt', sub { $x = $u gt 'a' }, '$u in string gt');
warns_exactly('string ge', sub { $x = $u ge 'a' }, '$u in string ge');
warns_exactly('abs', sub { $x = abs($u) }, '$u in abs');
warns_exactly('int', sub { $x = int($u) }, '$u in int');
warns_exactly('addition assignment right operand',
    sub { my $y = 1; $y += $u }, '$u in addition (+)');
warns_exactly('subtraction assignment right operand',
    sub { my $y = 1; $y -= $u }, '$u in subtraction (-)');
warns_exactly('negation', sub { $x = -$u }, '$u in negation (-)');
warns_exactly('concatenation right', sub { $x = 'a' . $u },
    '$u in concatenation (.) or string');
warns_exactly('concatenation left', sub { $x = $u . 'a' },
    '$u in concatenation (.) or string');
warns_exactly('concatenation assignment', sub { my $y = 'a'; $y .= $u },
    '$u in concatenation (.) or string');
warns_exactly('package scalar', sub { $x = $gs + 1 }, '$gs in addition (+)');

{
    use integer;
    warns_exactly('integer addition', sub { $x = $u + 1 }, '$u in integer addition (+)');
    warns_exactly('integer subtraction', sub { $x = $u - 1 }, '$u in integer subtraction (-)');
    warns_exactly('integer multiplication', sub { $x = $u * 2 },
        '$u in integer multiplication (*)');
    warns_exactly('integer division', sub { $x = $u / 1 }, '$u in integer division (/)');
    warns_exactly('integer modulus', sub { $x = $u % 2 }, '$u in integer modulus (%)');
    warns_exactly('integer negation', sub { $x = -$u }, '$u in integer negation (-)');
    warns_exactly('integer addition assignment right operand',
        sub { my $y = 1; $y += $u }, '$u in integer addition (+)');
}

# Elements are named after their aggregate, with Perl's subscript spelling.
my $i = 2;
my $k = 'kk';
warns_exactly('missing array element', sub { $x = $a[0] + 1 }, '$a[0] in addition (+)');
warns_exactly('negative array index', sub { $x = $a[-1] + 1 }, '$a[-1] in addition (+)');
warns_exactly('variable array index', sub { $x = $a[$i] + 1 }, '$a[2] in addition (+)');
warns_exactly('missing hash element', sub { $x = $h{k} + 1 }, '$h{"k"} in addition (+)');
warns_exactly('variable hash key', sub { $x = $h{$k} + 1 }, '$h{"kk"} in addition (+)');
warns_exactly('package array element', sub { $x = $ga[3] + 1 }, '$ga[3] in addition (+)');
warns_exactly('package hash element', sub { $x = $gh{z} + 1 }, '$gh{"z"} in addition (+)');
warns_exactly('element in comparison', sub { $x = $a[0] == 1 }, '$a[0] in numeric eq (==)');
warns_exactly('element in bitshift', sub { $x = $a[0] << 1 }, '$a[0] in left bitshift (<<)');
warns_exactly('element in concatenation', sub { $x = $h{q} . 'x' },
    '$h{"q"} in concatenation (.) or string');
{
    my @b = (1);
    $b[1] = undef;
    warns_exactly('existing undefined array element', sub { $x = $b[1] + 1 },
        '$b[1] in addition (+)');
}

# Hash keys are quoted and escaped like Perl's diagnostic output.
warns_exactly('key with quote', sub { $x = $h{'it"s'} + 1 }, '$h{"it\\"s"} in addition (+)');
warns_exactly('key with backslash', sub { $x = $h{'a\\b'} + 1 }, '$h{"a\\\\b"} in addition (+)');
warns_exactly('key with sigils', sub { $x = $h{'a$b@c'} + 1 }, '$h{"a$b@c"} in addition (+)');
warns_exactly('key with newline', sub { $x = $h{"a\nb"} + 1 }, '$h{"a\\nb"} in addition (+)');
warns_exactly('key with control and digit', sub { $x = $h{"\x{01}9"} + 1 },
    '$h{"\\0019"} in addition (+)');
warns_exactly('key with control', sub { $x = $h{"\x{01}b"} + 1 }, '$h{"\\1b"} in addition (+)');
warns_exactly('wide character key', sub { $x = $h{"\x{263a}"} + 1 },
    '$h{"\\x{263a}"} in addition (+)');
warns_exactly('long key', sub { $x = $h{'x' x 40} + 1 },
    '$h{"' . ('x' x 32) . '"...} in addition (+)');
warns_exactly('empty key', sub { $x = $h{''} + 1 }, '$h{""} in addition (+)');

# Defined operands and undefined assignment targets stay silent.
is_deeply([warnings_from(sub {
    my $d = 3;
    $x = $d << 1; $x = ~$d; $x = $d < 1; $x = $d eq 'a'; $x = abs($d); $x = int($d);
    my $t; $t += 1; $t = undef; $t -= 1; $t = undef; $t .= 'a';
    { use integer; $x = $d / 1; $x = $d % 2; $x = -$d; }
})], [], 'defined operands and undefined += -= .= targets do not warn');

is_deeply([warnings_from(sub {
    no warnings 'uninitialized';
    $x = $u << 1; $x = ~$u; $x = $u < 1; $x = $u eq 'a'; $x = abs($u); $x = int($u);
    $x = -$u; $x = $u x 2; $x = $u . 'a'; $x = $a[0] + 1; $x = $h{k} + 1;
    my $y = 1; $y += $u; $y -= $u;
    { use integer; $x = $u / 1; $x = $u % 2; $x = -$u; }
})], [], "no warnings 'uninitialized' suppresses these warnings");

{
    use warnings FATAL => 'uninitialized';
    my $ok = eval { $x = $u < 1; 1 };
    ok(!$ok, 'fatal uninitialized warning dies');
    like($@, qr/^Use of uninitialized value \$u in numeric lt \(<\)/,
        'fatal uninitialized warning message names the variable');
}

done_testing();
