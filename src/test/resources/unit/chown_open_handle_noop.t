use strict;
use warnings;
use Test::More tests => 3;
use File::Temp qw(tempfile);

my ($fh, $path) = tempfile();
is(chown(-1, -1, $fh), 1, 'no-op chown succeeds for an open handle');

close $fh or die "close temporary handle: $!";
$! = 0;
ok(!chown(-1, -1, $fh), 'no-op chown fails for a closed handle');
ok($! != 0, 'closed-handle no-op chown sets errno');

unlink $path or die "remove temporary file: $!";
