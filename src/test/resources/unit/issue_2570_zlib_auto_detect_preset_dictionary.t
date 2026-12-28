use strict;
use warnings;
use Test::More;
use Compress::Raw::Zlib qw(Z_OK Z_SYNC_FLUSH WANT_GZIP_OR_ZLIB);

my $dictionary = 'options head post put delete trace accept accept-charset accept-encoding connection content-type content-length';
my $plain = "accept-encoding: gzip,deflate\ncontent-type: text/plain\n";

my ($deflater, $status) = Compress::Raw::Zlib::Deflate->new(
    -WindowBits => 12,
    -Dictionary => $dictionary,
    -AppendOutput => 1,
);
ok($deflater, 'create zlib deflater with a preset dictionary');

my $compressed = '';
$status = $deflater->deflate($plain, $compressed);
cmp_ok($status, '==', Z_OK, 'compress protocol header bytes');
$status = $deflater->flush($compressed, Z_SYNC_FLUSH);
cmp_ok($status, '==', Z_OK, 'finish a sync-flushed zlib block');

my ($inflater, $inflate_status) = Compress::Raw::Zlib::Inflate->new(
    -WindowBits => WANT_GZIP_OR_ZLIB,
    -Dictionary => $dictionary,
    -AppendOutput => 1,
);
ok($inflater, 'create auto-detect inflater with the matching dictionary');

my $output = '';
$status = $inflater->inflate($compressed, $output);
cmp_ok($status, '==', Z_OK, 'auto-detected zlib stream accepts its configured dictionary');
is($output, $plain, 'auto-detected zlib stream returns the decompressed bytes');

done_testing();
