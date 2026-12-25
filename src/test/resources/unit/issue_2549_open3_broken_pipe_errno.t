use strict;
use warnings;
use Errno qw(EPIPE);
use IPC::Open3 qw(open3);
use Test::More tests => 3;

my $pid = open3(my $child_stdin, my $child_stdout, my $child_stderr,
    $^X, '-e', 'exit 0');
waitpid($pid, 0);
my $child_status = $?;

local $SIG{PIPE} = 'IGNORE';
my $written = syswrite($child_stdin, 'x');
ok(!defined $written, 'write to an exited child fails');
is(0 + $!, EPIPE, 'write to an exited child reports EPIPE');
is($child_status, 0, 'the child exit status remains available');
