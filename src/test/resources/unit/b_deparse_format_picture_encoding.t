use strict;
use warnings;
use B ();
use B::Deparse ();
use Test::More;

format BytePicture =
@<<<< @││ @>>>>
"left",   "middle", "right"
.
format ByteAsciiPicture =
Name: @<<<<
"plain"
.
{
    use utf8;
    format UnicodePicture =
@<<<< @││ @>>>>
"left",   "middle", "right"
.
    format UnicodeAsciiPicture =
Name: @<<<<
"plain"
.
}
our $value = 'Ada';
format InterpolatedPicture =
@<<<< @>>>>
"hello $value", 'literal'
.

my $deparse = B::Deparse->new('-si2');
sub body {
    my ($glob) = @_;
    return $deparse->indent($deparse->deparse_format(B::svref_2object($glob)->FORM));
}
my $byte_body = body(\*BytePicture);
my ($bytes) = split /\n/, $byte_body;
is($bytes, "\@<<<< \@" . ("\xe2\x94\x82" x 2) . ' @>>>>',
    'picture text outside use utf8 preserves its source octets');
ok(!utf8::is_utf8($bytes), 'the byte picture has no UTF-8 flag');
my $character_body = body(\*UnicodePicture);
my ($characters) = split /\n/, $character_body;
is($characters, "\@<<<< \@\x{2502}\x{2502} \@>>>>",
    'a picture in use utf8 preserves Unicode code points');
ok(utf8::is_utf8($characters), 'the Unicode picture has the UTF-8 flag');
ok(!utf8::is_utf8(body(\*ByteAsciiPicture)), 'an ASCII picture outside use utf8 stays byte-backed');
ok(utf8::is_utf8(body(\*UnicodeAsciiPicture)), 'an ASCII picture in use utf8 stays character-backed');
for my $format_body ($byte_body, $character_body) {
    like($format_body, qr/^; 'left', 'middle', 'right'$/m,
        'constant argument strings use canonical quotes and separators');
}
my $interpolated_body = body(\*InterpolatedPicture);
like($interpolated_body, qr/hello [^\n]*\$[^\n]*value/, 'interpolating arguments remain expressions');
like($interpolated_body, qr/'literal'/, 'a neighboring literal remains a literal');
done_testing;
