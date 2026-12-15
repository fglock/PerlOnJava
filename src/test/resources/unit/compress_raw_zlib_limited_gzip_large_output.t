use strict;
use warnings;

use Test::More tests => 4;
use Compress::Raw::Zlib qw(WANT_GZIP Z_OK Z_BUF_ERROR Z_STREAM_END);
use Compress::Zlib qw(memGzip);

my $plain = 'x' x 262144;
my $compressed = memGzip($plain);
my ($inflater, $init_status) = Compress::Raw::Zlib::Inflate->new(
    WindowBits => WANT_GZIP(),
    LimitOutput => 1,
    Bufsize => 131072,
);
is 0 + $init_status, Z_OK(), 'created a limited-output gzip inflater';

my $output = '';
my $status;
my $chunk_length = 0;
my $calls = 0;
do {
    my $chunk = '';
    $status = $inflater->inflate(\$compressed, $chunk);
    $chunk_length = length $chunk;
    $output .= $chunk;
    $calls++;
} while (($status == Z_OK() || $status == Z_BUF_ERROR())
    && (length($compressed) || $chunk_length)
    && $calls < 8);

is 0 + $status, Z_STREAM_END(), 'limited-output inflation reaches stream end';
is length($output), length($plain), 'limited-output inflation emits the complete body';
is $output, $plain, 'limited-output inflation preserves the body after 128 KiB';
