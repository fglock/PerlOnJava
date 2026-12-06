use strict;
use warnings;
use Test::More tests => 3;
use Compress::Zlib ();

my $payload = "binary\x00\xffpayload";
my $deflater = Compress::Zlib::deflateInit();
ok($deflater, 'stream deflater initializes');
my $compressed = $deflater->deflate(\$payload);
$compressed .= $deflater->flush();

my $inflater = Compress::Zlib::inflateInit();
my ($roundtrip, $status) = $inflater->inflate(\$compressed);
is($roundtrip, $payload, 'stream methods accept scalar references as byte data');
is(0 + $status, Compress::Zlib::Z_STREAM_END(),
    'stream inflation reports the end of the compressed data');
