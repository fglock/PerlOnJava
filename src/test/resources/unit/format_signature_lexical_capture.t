use strict;
use warnings;
use Test::More tests => 2;
use File::Temp qw(tempfile);

my ($capture_fh, $capture_path) = tempfile();
open my $saved_stdout, '>&STDOUT' or die "save STDOUT: $!";
open STDOUT, '>&', $capture_fh or die "redirect STDOUT: $!";

sub write_signature_lexical ($) {
    my $value = $_[0];
    write;
format STDOUT =
value @<<<<
$value
.
}

write_signature_lexical(1);
write_signature_lexical(2);

open STDOUT, '>&', $saved_stdout or die "restore STDOUT: $!";
close $capture_fh or die "close format capture: $!";
open my $captured_output, '<', $capture_path or die "read format capture: $!";
local $/;
my $formatted = <$captured_output>;
close $captured_output;
unlink $capture_path or die "unlink format capture: $!";

like($formatted, qr/value 1\s+value 2\s*\z/,
    'a format captures a signature lexical from each active interpreter frame');
ok(1, 'format registration completes without indexing outside the frame');
