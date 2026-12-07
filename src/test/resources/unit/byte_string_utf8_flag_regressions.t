use strict;
use warnings;
use Test::More;
use Encode qw(decode);
use File::Spec::Functions qw(catfile);
use File::Temp qw(tempfile);

my $heredoc = <<'OCTETS';
gzip-like payload: à
OCTETS
is(unpack('H*', $heredoc), unpack('H*', "gzip-like payload: \xc3\xa0\n"),
    'non-UTF-8 heredoc source preserves its source octets');

my $regex_bytes = '1år senare';
$regex_bytes =~ s/år/å/;
is(join(',', map { sprintf '%X', ord } split //, $regex_bytes),
    '31,C3,A5,20,73,65,6E,61,72,65',
    'non-UTF-8 source regex matches the same source octets');
my $dynamic_pattern = 'år';
my $dynamic = '1år senare';
$dynamic =~ s/$dynamic_pattern/å/;
is(join(',', map { sprintf '%X', ord } split //, $dynamic),
    '31,C3,A5,20,73,65,6E,61,72,65',
    'dynamic byte-string regex remains a control');
my $transliteration = "je vais à l'école";
$transliteration =~ tr/àâäãéèêëìîïòôöõùûüñ/AAAAYYYYIIIOOOOUUUN/;
is(unpack('H*', $transliteration),
    '6a652076616973204141206c274149636f6c65',
    'non-UTF-8 source transliteration maps source octets');

my $wide = chr(400) x 4;
{
    use bytes;
    is(length($wide), 8, 'use bytes length observes UTF-8 bytes');
    my $slice = substr($wide, 1, 2);
    is(unpack('H*', $slice), '90c6', 'use bytes substr indexes and slices bytes');
    $slice =~ tr/\000-\037\177-\377/./;
    is($slice, '..', 'use bytes transliteration maps byte ranges');
}

my $decoded = decode('UTF-8', pack('C*', 0xe6, 0x97, 0xa5, 0xe6, 0x9c, 0xac));
my $formatted = sprintf '%s', $decoded;
ok(utf8::is_utf8($formatted), 'sprintf keeps wide %s output UTF-8 flagged');
ok(!utf8::is_utf8(sprintf('%s', "\xe9")),
    'sprintf keeps downgradeable byte output unflagged');

my $path = catfile('t', 'data', 'image.gif');
ok(!utf8::is_utf8($path), 'catfile of byte-string components stays unflagged');
my $blob = $path . "\0" . pack('C*', 0x47, 0x49, 0x46, 0x89, 0xff, 0x00);
is(bytes::length($blob), length($path) + 7,
    'path header concatenated with binary payload retains its byte length');

my ($read_fh, $read_file) = tempfile();
binmode $read_fh;
print {$read_fh} pack('C*', 0x00, 0x03, 0x00, 0x01, 0x04, 0x09,
    0x00, 0x04, 0x00, 0x20, 0x04, 0x87) or die "write $read_file: $!";
seek($read_fh, 0, 0) or die "seek $read_file: $!";
my $reused = pack('U*', 0x2013, 0x20, 0x41, 0x72, 0x69, 0x61, 0x6c);
{
    use bytes;
    is(read($read_fh, $reused, 12), 12, 'read replaces an existing flagged scalar with raw bytes');
    is_deeply([unpack('n6', $reused)], [3, 1, 1033, 4, 32, 1159],
        'unpack sees bytes read into a formerly UTF-8 scalar');
}
close $read_fh or die "close $read_file: $!";
unlink $read_file or die "unlink $read_file: $!";

my ($fh, $file) = tempfile();
binmode $fh;
my $written = syswrite($fh, pack('C*', 0x50, 0x44, 0x46, 0x00, 0xff));
is($written, 5, 'syswrite writes serialized byte values');
close $fh or die "close $file: $!";
open my $read, '<:raw', $file or die "open $file: $!";
local $/;
is(unpack('H*', <$read>), '50444600ff', 'syswrite preserves serialized byte values');
close $read or die "close $file: $!";
unlink $file or die "unlink $file: $!";

done_testing();
