use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use Scalar::Util qw(weaken);
use Test::More;

sub connect_client {
    my ($listener) = @_;
    my $client = IO::Socket::INET->new(PeerAddr => '127.0.0.1', PeerPort => $listener->sockport)
        or die "connect: $!";
    return $client;
}

my $listener = IO::Socket::INET->new(LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 4)
    or die "listen: $!";

my (@mapped_weak, @mapped_peer);
{
    my @clients = map { connect_client($listener) } 1 .. 2;
    @mapped_weak = @clients;
    weaken($mapped_weak[0]);
    weaken($mapped_weak[1]);
    push @mapped_peer, scalar($listener->accept), scalar($listener->accept);
    ok(defined($clients[0]) && defined($clients[1]), 'map result owns both sockets in scope');
}
ok(!defined($mapped_weak[0]) && !defined($mapped_weak[1]), 'map result drops both sockets at scope exit');

my (@listed_weak, @listed_peer);
{
    my @clients = (connect_client($listener), connect_client($listener));
    @listed_weak = @clients;
    weaken($listed_weak[0]);
    weaken($listed_weak[1]);
    push @listed_peer, scalar($listener->accept), scalar($listener->accept);
    ok(defined($clients[0]) && defined($clients[1]), 'ordinary list owns both sockets in scope');
}
ok(!defined($listed_weak[0]) && !defined($listed_weak[1]), 'ordinary list drops both sockets at scope exit');

my @scalar_peer;
is(scalar(map { connect_client($listener) } 1 .. 2), 2, 'scalar map counts the temporary sockets');
push @scalar_peer, scalar($listener->accept), scalar($listener->accept);

for my $case (['mapped', \@mapped_peer], ['listed', \@listed_peer], ['scalar map', \@scalar_peer]) {
    my ($label, $peers) = @$case;
    for my $peer (@$peers) {
        my $ready = IO::Select->new($peer)->can_read(0.25);
        ok($ready, "$label peer becomes readable after scope exit");
        if ($ready) {
            is($peer->sysread(my $data, 1), 0, "$label peer sees EOF");
        }
        close $peer;
    }
}
close $listener;
done_testing();
