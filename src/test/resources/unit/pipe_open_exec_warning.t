use strict;
use warnings;
use Errno qw(ENOENT);
use File::Spec;
use File::Temp qw(tempdir tempfile);
use Test::More;

plan skip_all => 'requires POSIX pipe-open behavior' if $^O eq 'MSWin32';

my $command = File::Spec->catfile(tempdir(CLEANUP => 1), 'absent-command');
my ($capture) = tempfile();
open my $original_error, '>&', \*STDERR or die "save stderr: $!";
open STDERR, '>&', $capture or die "capture stderr: $!";

my $read_opened = open(my $read_pipe, '-|', $command);
my $read_errno = 0 + $!;
my $write_opened = open(my $write_pipe, '|-', $command);
my $write_errno = 0 + $!;
my $list_opened = open(my $list_pipe, '-|', $command, 'argument');
my $list_errno = 0 + $!;
my ($quiet_opened, $quiet_errno);
{
    no warnings 'exec';
    $quiet_opened = open(my $quiet_pipe, '-|', $command);
    $quiet_errno = 0 + $!;
}

my $valid_read = open(my $valid_pipe, '-|', '/bin/echo', 'pipe-control');
my $valid_output = $valid_read ? <$valid_pipe> : undef;
my $valid_close = $valid_read && close($valid_pipe);

open STDERR, '>&', $original_error or die "restore stderr: $!";
seek($capture, 0, 0) or die "read captured stderr: $!";
my @warned = <$capture>;
my $message = qr/^Can't exec "\Q$command\E": .* at /;
ok(!$read_opened, 'read pipe open fails for missing executable');
is($read_errno, ENOENT, 'read pipe keeps missing executable errno');
like($warned[0], $message, 'read pipe reports missing executable');
ok(!$write_opened, 'write pipe open fails for missing executable');
is($write_errno, ENOENT, 'write pipe keeps missing executable errno');
like($warned[1], $message, 'write pipe reports missing executable');
ok(!$list_opened, 'list form pipe open fails for missing executable');
is($list_errno, ENOENT, 'list form keeps missing executable errno');
like($warned[2], $message, 'list form reports executable without arguments');
ok(!$quiet_opened, 'disabled exec warning does not change failure');
is($quiet_errno, ENOENT, 'disabled warning preserves errno');
is(scalar @warned, 3, 'only enabled failed launches emit exec warnings');
ok($valid_read && $valid_close, 'ordinary executable pipe opens and closes');
is($valid_output, "pipe-control\n", 'ordinary executable pipe returns child output');
done_testing();
