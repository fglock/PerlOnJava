use strict;
use warnings;
use Errno qw(ENOENT);
use Fcntl qw(O_CREAT O_EXCL O_WRONLY);
use File::Temp qw(tempdir);
use Test::More tests => 2;

my $dir = tempdir(CLEANUP => 1);
my $path = "$dir/missing/child";
$! = 0;
my $opened = sysopen(my $fh, $path, O_WRONLY | O_CREAT | O_EXCL, 0600);

ok(!defined $opened, 'sysopen fails when the parent directory is missing');
is(0 + $!, ENOENT, 'sysopen reports ENOENT for a missing parent directory');
