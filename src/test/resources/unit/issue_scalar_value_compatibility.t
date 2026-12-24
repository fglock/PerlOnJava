use strict;
use warnings;
use Config;
use Test::More;

{
    my @entries;
    my $value = "CAS_Dir 00 \n";
    $value .= "\0";
    $value .= join('', @entries);

    ok(!utf8::is_utf8($value), 'empty join preserves byte-string semantics');
}

{
    my $value = -1;
    $value = ($value << 8) | 128;

    is(unpack('l', pack('l', $value)), -128,
        'signed 32-bit pack preserves low bits of a large integer');
    is(unpack('l>', pack('l>', $value)), -128,
        'big-endian signed 32-bit pack preserves low bits');
}

{
    use integer;

    is(2 ** 63 - 1, '9223372036854775807',
        'integer exponentiation preserves IV_MAX before subtraction');
}

{
    no warnings;
    use integer;

    is(2 ** 63 - 1, '9223372036854775807',
        'warning-free integer exponentiation preserves IV_MAX');
}

{
    use B ();

    my $power = 2 ** 63;
    ok(B::svref_2object(\$power)->FLAGS & B::SVp_NOK(),
        'power outside signed IV range retains NV flags');
}

{
    use B ();

    my $integer = 1;
    $integer += 0.0;
    ok(!(B::svref_2object(\$integer)->FLAGS & B::SVp_NOK()),
        'integer plus zero NV retains integer flags');

    my $integer_text = '10';
    $integer_text += 0.0;
    ok(!(B::svref_2object(\$integer_text)->FLAGS & B::SVp_NOK()),
        'integer text plus zero NV retains integer flags');

    my $integral_nv = 1;
    $integral_nv += 2.0;
    ok(!(B::svref_2object(\$integral_nv)->FLAGS & B::SVp_NOK()),
        'integer plus nonzero integral NV retains integer flags');

    my $large_integer = 9007199254740993;
    $large_integer += 0.0;
    is("$large_integer", '9007199254740993',
        'integer addition with an NV preserves exact values above 2**53');

    my $fractional = 0.5 + 0.5;
    ok(B::svref_2object(\$fractional)->FLAGS & B::SVp_NOK(),
        'fractional operands retain NV flags when their sum is integral');
}

{
    my $max_int = ~0 >> 1;
    my $min_int = -1 - $max_int;

    if (!$Config{d_nv_preserves_uv}) {
        my $nv = $min_int - 1;
        my $offset = 1;
        while (($nv + $offset) == $min_int) {
            $offset++;
        }
        $min_int += $offset;
    }

    for my $delta (-3 .. -1) {
        my $range_failed;
        eval {
            my $limit = 0;
            for ($min_int + $delta .. $min_int + 10) {
                last if $limit++ > 100;
            }
        };
        $range_failed = $@ ? 1 : 0;
        ok($range_failed, "range rejects a lower bound below IV_MIN ($delta)");
    }
}

{
    no warnings;
    use B ();

    my $sum = 1 + 0.0;
    ok(!(B::svref_2object(\$sum)->FLAGS & B::SVp_NOK()),
        'ordinary addition retains integer flags');

    my $compound = 9007199254740993;
    $compound += 0.0;
    is("$compound", '9007199254740993',
        'ordinary compound addition preserves exact large integers');
}

{
    use version;

    is(version->new('20080915000512.0')->numify, '2147483647.000',
        'decimal version numify caps overflowing major components');
}

done_testing();
