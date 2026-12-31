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

my $utf8 = pack 'C*', 0xC4, 0x80;
my $byte = pack 'C', 0xFC;
my $accent = pack 'C*', 0xC3, 0xA9;
my ($value, $error) = load_octets(<<"CODE");
use strict;
use warnings FATAL => 'all';
my \$wide;
{
    use utf8;
    \$wide = "$utf8$accent";
}
my \$octet = "$byte";
[ord(\$wide), ord(substr(\$wide, 1, 1)), !!utf8::is_utf8(\$wide), ord(\$octet), !!utf8::is_utf8(\$octet)];
CODE
is($error, '', 'the UTF-8 lexical block does not validate later byte source');
is_deeply($value, [256, 233, 1, 252, ''], 'the two lexical regions preserve their own string representations');

($value, $error) = load_octets(<<"CODE");
use strict;
use warnings FATAL => 'all';
use utf8;
my \$wide = "$utf8";
no utf8;
my \$octet = "$byte";
[ord(\$wide), ord(\$octet)];
CODE
is($error, '', 'explicit no utf8 changes interpretation of the following source');
is_deeply($value, [256, 252], 'valid UTF-8 and unencoded octets both survive explicit switching');

($value, $error) = load_octets(<<"CODE");
use strict;
my \$wide;
{
    use utf8;
    \$wide = <<'UNICODE';
$utf8
UNICODE
}
my \$octet = "$byte";
[ord(\$wide), !!utf8::is_utf8(\$wide), ord(\$octet)];
CODE
is($error, '', 'a heredoc uses the lexical UTF-8 hint on its declaration');
is_deeply($value, [256, 1, 252], 'UTF-8 heredoc data decode while later octets remain intact');

($value, $error) = load_octets(qq{use utf8;\nmy \$bad = "$byte";\n1;\n});
ok(!defined $value, 'a malformed byte in the active UTF-8 scope is fatal');
like($error, qr/Malformed UTF-8 character: .*unexpected non-continuation byte.*line 2/s,
    'the diagnostic points to the malformed literal');

my $overlong = pack 'C*', 0xC0, 0xAF;
(undef, $error) = load_octets(qq{use utf8;\nmy \$bad = "$overlong";\n1;\n});
like($error, qr/Malformed UTF-8 character: .*overlong.*line 2/s, 'an overlong sequence remains invalid');

(undef, $error) = load_octets(qq{use utf8;\n# invalid $byte\n1;\n});
like($error, qr/Malformed UTF-8 character: .*line 2/s, 'UTF-8 validation also covers consumed comment bytes');

my $extended = pack 'C*', 0xF4, 0x90, 0x80, 0x80;
($value, $error) = load_octets(qq{use utf8;\nord("$extended");\n});
is($error, '', 'a complete Perl extended code point is accepted');
is($value, 0x110000, 'the extended code point survives source decoding');

done_testing;
