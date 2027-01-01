use strict;
use warnings;
use Test::More;

# 1. Non-fatal warnings captured via $SIG{__WARN__}
{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };

    my $bytes = pack("C", 300) . pack("c", 200) . pack("C", -1);
    is($bytes, "\x2c\xc8\xff", "wrapped byte payload matches Perl");
    is(scalar(@warnings), 3, "three wrap warnings emitted");
    like($warnings[0], qr/^Character in 'C' format wrapped in pack/, "C(300) warning");
    like($warnings[1], qr/^Character in 'c' format wrapped in pack/, "c(200) warning");
    like($warnings[2], qr/^Character in 'C' format wrapped in pack/, "C(-1) warning");
}

# 2. Boundary values and fractional truncation do not warn
{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };

    is(pack("C", 0), "\x00", "C(0)");
    is(pack("C", 255), "\xff", "C(255)");
    is(pack("C", 255.9), "\xff", "C(255.9) truncates before range check");
    is(pack("c", -128), "\x80", "c(-128)");
    is(pack("c", 127), "\x7f", "c(127)");
    is(scalar(@warnings), 0, "no warnings for in-range values");
}

# 3. U0C mode still warns
{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };
    my $x = pack("U0C", 300);
    is(scalar(@warnings), 1, "U0C(300) emits warning");
    like($warnings[0], qr/^Character in 'C' format wrapped in pack/, "U0C(300) warning text");
}

# 4. no warnings "pack" suppresses the warning
{
    no warnings "pack";
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };
    is(pack("C", 256), "\x00", "no warnings 'pack' still packs wrapped byte");
    is(scalar(@warnings), 0, "no warnings 'pack' suppresses wrap warning");
}

# 5. use warnings FATAL => 'all' turns wrap warnings into exceptions
{
    use warnings FATAL => 'all';
    my %cases = (
        'c(-1)'  => do { eval { my $x = pack('c', -1); 1 }; "$@\n" },
        'c(256)' => do { eval { my $x = pack('c', 256); 1 }; "$@\n" },
        'C(-1)'  => do { eval { my $x = pack('C', -1); 1 }; "$@\n" },
        'C(256)' => do { eval { my $x = pack('C', 256); 1 }; "$@\n" },
    );
    is($cases{'c(-1)'}, "\n", "c(-1) does not die under FATAL");
    like($cases{'c(256)'}, qr/^Character in 'c' format wrapped in pack/, "c(256) dies under FATAL");
    like($cases{'C(-1)'}, qr/^Character in 'C' format wrapped in pack/, "C(-1) dies under FATAL");
    like($cases{'C(256)'}, qr/^Character in 'C' format wrapped in pack/, "C(256) dies under FATAL");
}

done_testing();
