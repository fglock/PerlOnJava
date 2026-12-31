use strict;
use warnings;
use File::Temp qw(tempfile);
use Test::More;

sub load_octets {
    my ($source) = @_;
    my ($file, $name) = tempfile(SUFFIX => '.pl', UNLINK => 1);
    binmode $file, ':raw';
    print {$file} $source;
    close $file or die "close $name: $!";
    local $@;
    my $diagnostics = '';
    local $SIG{__WARN__} = sub { $diagnostics .= $_[0] };
    my $value = do $name;
    return ($value, $diagnostics . $@);
}

# 1. Singular "1 byte available" for truncated 4-byte UTF-8 lead at EOF
my (undef, $err_short) = load_octets("BEGIN { \$^H = 0x800000 }\xF3");
like(
    $err_short,
    qr/Malformed UTF-8 character: \\xf3 \(too short; 1 byte available, need 4\)/,
    'truncated UTF-8 lead byte reports singular "1 byte available"'
);

# 2. Line-level UTF-8 validation catches malformed bytes later on the same line
my (undef, $err_line) = load_octets("BEGIN { \$^H = 0x800000 }\n   0m 0\xB5\xB500\xB5\0");
like(
    $err_line,
    qr/Malformed UTF-8 character: \\xb5 \(unexpected continuation byte 0xb5, with no preceding start byte\)/,
    'malformed UTF-8 byte later on the same line is diagnosed before syntax error'
);

# 3. Overlong 0xC1 lead byte followed by non-continuation byte emits both diagnostics
my (undef, $err_c1) = load_octets("use utf8;y'0\xC1''");
like(
    $err_c1,
    qr/Malformed UTF-8 character: \\xc1\\x27 \(unexpected non-continuation byte 0x27, immediately after start byte 0xc1; need 2 bytes, got 1\)/,
    '0xC1 followed by non-continuation byte reports unexpected non-continuation byte'
);
like(
    $err_c1,
    qr/Malformed UTF-8 character: \\xc1.*?\(any UTF-8 sequence that starts with "\\xc1" is overlong/,
    '0xC1 followed by non-continuation byte also reports overlong sequence'
);

done_testing();
