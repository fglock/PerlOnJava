use strict;
use warnings;
use utf8;
use Test::More tests => 6;
use Encode qw(encode decode);
use File::Temp qw(tempfile);
use PerlIO;
use Pod::Text;

my $text = "café — 日本語\n";
my $expected_bytes = encode('UTF-8', $text);

sub read_raw_file {
    my ($path) = @_;
    open my $fh, '<:raw', $path or die "open $path: $!";
    local $/;
    return <$fh>;
}

my ($control, $control_path) = tempfile();
close $control or die "close control tempfile: $!";
open $control, '>:encoding(UTF-8)', $control_path
    or die "open UTF-8 control: $!";
print {$control} $text or die "write UTF-8 control: $!";
close $control or die "close UTF-8 control: $!";
is(read_raw_file($control_path), $expected_bytes,
    'open-time UTF-8 encoding is the positive control');
unlink $control_path or die "unlink control: $!";

my ($fh, $path) = tempfile();
ok(binmode($fh, ':encoding(utf-8)'), 'binmode installs UTF-8 encoding');
my @layers = PerlIO::get_layers($fh, output => 1);
ok((scalar grep { /^encoding\(/i } @layers) > 0,
    'PerlIO reports an active encoding layer after binmode');
my @details = PerlIO::get_layers($fh, output => 1, details => 1);
ok($details[-1] & PerlIO::F_UTF8(),
    'PerlIO details mark the encoding layer as UTF-8');
print {$fh} $text or die "write after binmode: $!";
close $fh or die "close encoded tempfile: $!";
is(read_raw_file($path), $expected_bytes,
    'binmode UTF-8 encoding writes the same UTF-8 bytes as open-time encoding');
unlink $path or die "unlink output: $!";

my ($pod_fh, $pod_path) = tempfile();
binmode($pod_fh, ':encoding(utf-8)') or die "binmode UTF-8 for Pod::Text: $!";
my $parser = Pod::Text->new();
$parser->output_fh($pod_fh);
$parser->parse_string_document("=encoding UTF-8\n\n=head1 café\n\nUTF-8 output.\n");
close $pod_fh or die "close Pod::Text output: $!";
like(decode('UTF-8', read_raw_file($pod_path)), qr/café/,
    'Pod::Text does not double-encode output with a binmode UTF-8 layer');
unlink $pod_path or die "unlink Pod::Text output: $!";
