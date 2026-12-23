use strict;
use warnings;
use Test::More tests => 2;
use File::Temp qw(tempfile);

my ($fh, $path) = tempfile();
my @stat = stat($fh);
is(chown($stat[4], $stat[5], $fh), 1,
   'chown accepts an open path-backed filehandle');
is(chown($stat[4] + 1, $stat[5], $fh), 0,
   'chown reports unsupported ownership changes without throwing');
close $fh or die "close temporary file: $!";
unlink $path or die "remove temporary file: $!";
