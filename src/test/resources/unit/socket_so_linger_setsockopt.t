use strict;
use warnings;
use Test::More;
use IO::Socket::INET;
use Socket qw(SOL_SOCKET SO_LINGER);

my $listener = IO::Socket::INET->new(
    LocalAddr => '127.0.0.1',
    LocalPort => 0,
    Listen    => 1,
    ReuseAddr => 1,
) or die "listen: $!";

my $client = IO::Socket::INET->new(
    PeerAddr => '127.0.0.1',
    PeerPort => $listener->sockport,
    Proto    => 'tcp',
) or die "connect: $!";

my $accepted = $listener->accept or die "accept: $!";
ok(setsockopt($client, SOL_SOCKET, SO_LINGER, pack('ii', 1, 0)),
    'setsockopt accepts the native SO_LINGER structure');

my $linger = getsockopt($client, SOL_SOCKET, SO_LINGER);
is(length($linger), 2 * length(pack('i', 0)),
    'getsockopt returns both SO_LINGER integers');
is_deeply([unpack('ii', $linger)], [1, 0],
    'SO_LINGER retains enabled and timeout values');

close $client;
close $accepted;
close $listener;
done_testing();
