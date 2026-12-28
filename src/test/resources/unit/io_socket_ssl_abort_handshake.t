use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Scalar::Util qw(weaken);
use Test::More;

my $data = 'src/test/resources/module/Net-SSLeay/t/data';
for my $begun (0, 1) {
    my $label = $begun ? 'started but idle' : 'deferred and untouched';
    subtest $label => sub {
        my $listener = IO::Socket::INET->new(LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 1)
            or die "listen: $!";
        my $client = IO::Socket::INET->new(PeerAddr => '127.0.0.1', PeerPort => $listener->sockport)
            or die "connect: $!";
        my $server = $listener->accept or die "accept: $!";
        close $listener;
        $server->blocking(0);
        my $callback = sub { $begun };
        my $options = {
            SSL_server => 1, SSL_startHandshake => 0,
            SSL_cert_file => "$data/simple-cert.certchain.pem", SSL_key_file => "$data/simple-cert.key.pem",
            SSL_create_ctx_callback => $callback,
        };
        weaken($callback);
        my $ready = IO::Socket::SSL->start_SSL($server, %$options);
        %$options = ();
        ok($ready, 'setup succeeded') or diag($IO::Socket::SSL::SSL_ERROR);
        if ($begun) {
            my $ready = $server->accept_SSL;
            ok(!$ready && $IO::Socket::SSL::SSL_ERROR == SSL_WANT_READ, 'server is waiting for client bytes');
        }
        ok(!IO::Select->new($client)->can_read(0), 'server emitted no initial data');
        my $close = $server->close;
        ok($close, 'closing incomplete TLS succeeds') or diag("$!");
        ok(!defined fileno($server), 'server descriptor is closed');
        ok(IO::Select->new($client)->can_read(1), 'client becomes readable after server close');
        my $count = $client->sysread(my $data, 64);
        is($count, 0, 'client sees raw EOF without TLS shutdown bytes') or diag(unpack('H*', $data));
        undef $ready;
        undef $server;
        ok(!$callback, 'releasing the closed socket also releases the context callback');
    };
}
done_testing();
