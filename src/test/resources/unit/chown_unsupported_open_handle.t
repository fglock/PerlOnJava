use strict;
use warnings;
use Test::More tests => 1;
use Config;
use File::Temp qw(tempfile);

my ($fh, $path) = tempfile();
close $fh or die "close temporary file: $!";
open my $input, '<', $path or die "open temporary file: $!";

if (($Config{d_fchown} || '') eq 'define') {
    my @stat = stat($path);
    is(chown($stat[4], $stat[5], $input), 1, 'same-owner open-handle chown is a no-op');
} else {
    eval { chown(0, 0, $input); 1 };
    like($@, qr/^The fchown function is unimplemented at/, 'unsupported open-handle chown reports unimplemented');
}

close $input or die "close temporary input: $!";
unlink $path or die "remove temporary file: $!";
