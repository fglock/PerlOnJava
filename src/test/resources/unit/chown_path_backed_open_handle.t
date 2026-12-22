use strict;
use warnings;
use Test::More tests => 2;
use Config;
use File::Temp qw(tempfile);

my ($fh, $path) = tempfile();
close $fh or die "close temporary file: $!";
open my $input, '<', $path or die "open temporary file: $!";

if (($Config{d_fchown} || '') eq 'define') {
    my @stat = stat($path);
    is(chown($stat[4], $stat[5], $input), 1, 'same-owner open-handle chown is a no-op');
    SKIP: {
        skip 'root can change file ownership', 1 if $stat[4] == 0;
        is(chown($stat[4] + 1, $stat[5], $input), 0,
           'different requested owner returns false without an exception');
    }
} else {
    my @stat = stat($path);
    is(chown($stat[4], $stat[5], $input), 1, 'same-owner open-handle chown is a no-op');
    eval { chown(0, 0, $input); 1 };
    like($@, qr/^The fchown function is unimplemented at/, 'unsupported open-handle chown reports unimplemented');
}

close $input or die "close temporary input: $!";
unlink $path or die "remove temporary file: $!";
