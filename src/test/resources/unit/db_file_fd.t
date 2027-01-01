use strict;
use warnings;
use Test::More;
use DB_File;
use Fcntl qw(:flock O_RDWR O_CREAT);
use File::Temp qw(tempdir);
use File::Spec;

my $tmpdir = tempdir(CLEANUP => 1);
my $db_path = File::Spec->catfile($tmpdir, 'test_fd.db');

my %hash;
my $obj = tie %hash, 'DB_File', $db_path, O_RDWR | O_CREAT, 0644;
ok($obj, 'tie DB_File succeeds');

$hash{key1} = 'val1';
$obj->sync;

my $fd = $obj->fd;
ok(defined $fd && $fd >= 0, "fd() returns a non-negative descriptor ($fd)");

my $dup_ok = open(my $fh, '+<&=', $fd);
ok($dup_ok, 'open("+<&=", $fd) succeeds') or diag("error: $!");
ok(flock($fh, LOCK_EX), 'flock(LOCK_EX) on duped fd succeeds') or diag("error: $!");
ok(flock($fh, LOCK_UN), 'flock(LOCK_UN) on duped fd succeeds') or diag("error: $!");
close $fh;

is($hash{key1}, 'val1', 'DB_File data remains accessible after dup and flock');

undef $obj;
untie %hash;

my %mem;
my $mem_obj = tie %mem, 'DB_File', undef;
ok($mem_obj, 'in-memory DB_File tie succeeds');
is($mem_obj->fd, -1, 'in-memory DB_File fd() returns -1');
undef $mem_obj;
untie %mem;

done_testing();
