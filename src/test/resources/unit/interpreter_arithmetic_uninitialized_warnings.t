use strict;
use warnings;
use Test::More;

# Arithmetic on an undefined lexical warns under "uninitialized" with the
# variable name, on every backend, and stays silent under "no warnings".

my @warnings;
local $SIG{__WARN__} = sub { push @warnings, $_[0] };

sub warnings_from {
    my ($code) = @_;
    @warnings = ();
    $code->();
    my @got = @warnings;
    @warnings = ();
    return @got;
}

sub uninit_ok {
    my ($label, $code, $pattern) = @_;
    my @got = warnings_from($code);
    is(scalar(@got), 1, "$label emits one warning")
        or diag explain \@got;
    like($got[0] // '', qr/^Use of uninitialized value $pattern at \S+ line \d+\.$/,
        "$label warning text");
}

my ($x, $y) = (undef, 4);
my $r;

# Positive control: addition already warned on both backends.
uninit_ok('addition', sub { $r = $x + 1 }, qr/\$x in addition \(\+\)/);

uninit_ok('subtraction', sub { $r = $x - 1 }, qr/\$x in subtraction \(-\)/);
uninit_ok('multiplication', sub { $r = $x * 2 }, qr/\$x in multiplication \(\*\)/);
uninit_ok('right operand of multiplication', sub { $r = 2 * $x },
    qr/\$x in multiplication \(\*\)/);
uninit_ok('division', sub { $r = $x / 1 }, qr/\$x in division \(\/\)/);
uninit_ok('modulus', sub { $r = $x % 3 }, qr/\$x in modulus \(%\)/);
uninit_ok('exponentiation', sub { $r = $x ** 2 }, qr/\$x in exponentiation \(\*\*\)/);
uninit_ok('nested expression', sub { $r = ($x * 2) + $y },
    qr/\$x in multiplication \(\*\)/);
is($r, 4, 'nested expression result');

our $g;
uninit_ok('package variable', sub { $r = $g * 2 }, qr/\$g in multiplication \(\*\)/);

{
    my @got = warnings_from(sub { $r = -$x });
    is(scalar(@got), 1, 'negation emits one warning') or diag explain \@got;
    like($got[0] // '', qr/^Use of uninitialized value \$x in /, 'negation names the variable');
}

{
    use integer;
    uninit_ok('integer addition', sub { $r = $x + 1 },
        qr/\$x in (?:integer )?addition \(\+\)/);
    uninit_ok('integer subtraction', sub { $r = $x - 1 },
        qr/\$x in (?:integer )?subtraction \(-\)/);
    uninit_ok('integer multiplication', sub { $r = $x * 2 },
        qr/\$x in (?:integer )?multiplication \(\*\)/);
}

uninit_ok('multiply assignment', sub { my $t; $t *= 2 }, qr/\$t in multiplication \(\*\)/);

# Increment, decrement and additive assignment on undef do not warn.
is(scalar(warnings_from(sub { my $t; $t++; $t = undef; $t--; $t = undef; ++$t;
    $t = undef; --$t; $t = undef; $t += 1; $t = undef; $t -= 1 })), 0,
    'increment, decrement, += and -= on undef do not warn');

is(scalar(warnings_from(sub {
    no warnings;
    $r = $x + 1; $r = $x - 1; $r = $x * 2; $r = $x / 1; $r = $x % 3;
    $r = $x ** 2; $r = -$x;
    use integer;
    $r = $x + 1; $r = $x - 1; $r = $x * 2;
})), 0, 'no warnings suppresses arithmetic warnings');

is(scalar(warnings_from(sub {
    no warnings 'uninitialized';
    $r = $x - 1; $r = $x * 2; $r = $x / 1; $r = $x % 3; $r = $x ** 2; $r = -$x;
})), 0, "no warnings 'uninitialized' suppresses arithmetic warnings");

{
    use warnings FATAL => 'uninitialized';
    my $ok = eval { $r = $x * 2; 1 };
    ok(!$ok, 'fatal uninitialized warning dies');
    like($@, qr/^Use of uninitialized value \$x in multiplication \(\*\)/,
        'fatal uninitialized warning message');
}

done_testing();
