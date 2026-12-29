use strict;
use warnings;
use Test::More;
use Errno qw(EPIPE ECONNRESET);
use Socket qw(SOL_SOCKET SO_LINGER);
use IO::Socket::INET;

plan skip_all => 'TCP reset behavior is not available on Windows' if $^O eq 'MSWin32';

$SIG{PIPE} = 'IGNORE';

my $listener = IO::Socket::INET->new(
    LocalAddr => '127.0.0.1',
    LocalPort => 0,
    Listen    => 1,
    ReuseAddr => 1,
) or die "listener: $!";
my $client = IO::Socket::INET->new(
    PeerAddr => '127.0.0.1',
    PeerPort => $listener->sockport,
    Proto    => 'tcp',
) or die "client: $!";
my $server = $listener->accept or die "accept: $!";

setsockopt($client, SOL_SOCKET, SO_LINGER, pack('ii', 1, 0))
    or die "setsockopt SO_LINGER: $!";
close $client;
select undef, undef, undef, 0.05;

my $written;
for (1 .. 100) {
    $written = syswrite($server, 'x' x 65536);
    last unless defined $written;
    select undef, undef, undef, 0.01;
}

ok !defined($written), 'syswrite returns undef after the peer resets the connection';
ok $! == EPIPE || $! == ECONNRESET, 'syswrite reports a broken or reset connection';

done_testing;
