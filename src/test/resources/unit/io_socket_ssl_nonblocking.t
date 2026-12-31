use strict;
use warnings;
use IO::Poll qw(POLLIN POLLOUT);
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Test::More;
use Time::HiRes qw(time);

my $fixtures = 'src/test/resources/module/Net-SSLeay/t/data';
my $host = 'simple-cert.net-ssleay.example';
my $root = "$fixtures/root-ca.cert.pem";

sub tcp_pair {
    my $listener = IO::Socket::INET->new(
        LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 1,
    ) or die "listen: $!";
    my $client = IO::Socket::INET->new(
        PeerAddr => '127.0.0.1', PeerPort => $listener->sockport,
    ) or die "connect: $!";
    my $server = $listener->accept or die "accept: $!";
    close $listener;
    $client->blocking(0);
    $server->blocking(0);
    return ($client, $server);
}

sub deferred_tls {
    my ($client, $server, $ca, $identity, $errors) = @_;
    my $report = sub { push @$errors, $_[1] };
    my $server_ssl = IO::Socket::SSL->start_SSL($server,
        SSL_server => 1,
        SSL_startHandshake => 0,
        SSL_cert_file => "$fixtures/simple-cert.certchain.pem",
        SSL_key_file => "$fixtures/simple-cert.key.pem",
        SSL_error_trap => $report,
    );
    my $server_error = $IO::Socket::SSL::SSL_ERROR;
    my $client_ssl = IO::Socket::SSL->start_SSL($client,
        SSL_startHandshake => 0,
        SSL_hostname => $host,
        SSL_verifycn_name => $identity,
        SSL_verifycn_scheme => 'http',
        SSL_verify_mode => SSL_VERIFY_PEER,
        SSL_ca_file => $ca,
        SSL_error_trap => $report,
    );
    return ($client_ssl && $server_ssl, $server_error, $IO::Socket::SSL::SSL_ERROR);
}

sub ready {
    my ($socket, $want) = @_;
    return 0 unless $want == SSL_WANT_READ || $want == SSL_WANT_WRITE;
    my $poll = IO::Poll->new;
    my $events = $want == SSL_WANT_READ ? POLLIN : POLLOUT;
    $poll->mask($socket, $events);
    return $poll->poll(0) && ($poll->events($socket) & $events);
}

sub handshake {
    my ($client, $server, $errors, $check_first_step) = @_;
    my $client_done = $client->connect_SSL ? 1 : 0;
    my $client_need = $IO::Socket::SSL::SSL_ERROR;
    if ($check_first_step) {
        ok(!$client_done && ($!{EWOULDBLOCK} || $!{EAGAIN}) && $client_need == SSL_WANT_READ,
            'first handshake step requests read readiness');
    }
    my $server_done = 0;
    my $server_need = SSL_WANT_READ;
    my $deadline = time + 3;
    while (time < $deadline && !($server_done && $client_done) && !@$errors) {
        if (!$server_done && ready($server, $server_need)) {
            $server_done = $server->accept_SSL ? 1 : 0;
            $server_need = $IO::Socket::SSL::SSL_ERROR;
        }
        if (!$client_done && ready($client, $client_need)) {
            $client_done = $client->connect_SSL ? 1 : 0;
            $client_need = $IO::Socket::SSL::SSL_ERROR;
        }
        select undef, undef, undef, 0.001;
    }
    return $server_done && $client_done;
}

sub read_some {
    my ($socket, $length) = @_;
    my $want = SSL_WANT_READ;
    my $deadline = time + 3;
    while (time < $deadline) {
        if ($socket->pending || ready($socket, $want)) {
            my $count = $socket->sysread(my $data, $length);
            return $count ? $data : '' if defined $count;
            return unless $!{EWOULDBLOCK} || $!{EAGAIN};
            $want = $IO::Socket::SSL::SSL_ERROR;
        }
        select undef, undef, undef, 0.001;
    }
    return;
}

sub write_some {
    my ($socket, $data) = @_;
    my $want = SSL_WANT_WRITE;
    my $deadline = time + 3;
    while (time < $deadline) {
        if (ready($socket, $want)) {
            my $count = $socket->syswrite($data);
            return $count if defined $count;
            return unless $!{EWOULDBLOCK} || $!{EAGAIN};
            $want = $IO::Socket::SSL::SSL_ERROR;
        }
        select undef, undef, undef, 0.001;
    }
    return;
}

subtest 'non-TLS socket readiness' => sub {
    my ($client, $server) = tcp_pair();
    ok(!ready($server, SSL_WANT_READ), 'no plaintext is ready initially');
    is($client->syswrite('x'), 1, 'write to plain socket');
    ok(IO::Select->new($server)->can_read(1), 'select observes the plain socket');
    ok(ready($server, SSL_WANT_READ), 'poll observes the plain socket');
    is($server->sysread(my $data, 1), 1, 'read from plain socket');
    is($data, 'x', 'plain socket is unchanged');
};

subtest 'deferred verified handshake and buffered reads' => sub {
    my ($client, $server) = tcp_pair();
    my ($client_fd, $server_fd) = (fileno($client), fileno($server));
    my @errors;
    my ($installed, @setup_error) = deferred_tls($client, $server, $root, $host, \@errors);
    ok($installed, 'defer TLS on both ends') or diag(@setup_error);
    return unless $installed;
    is(fileno($client), $client_fd, 'client upgrade preserves the descriptor');
    is(fileno($server), $server_fd, 'server upgrade preserves the descriptor');
    ok(!IO::Select->new($server)->can_read(0), 'deferred setup emits no transport bytes');

    my $connected = handshake($client, $server, \@errors, 1);
    ok($connected, 'complete both handshakes using poll');
    is_deeply(\@errors, [], 'no fatal error fires');
    return unless $connected;
    ok($client->get_cipher, 'client exposes the negotiated cipher');
    ok($client->peer_certificate, 'client exposes the verified peer');

    my $request = "GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n";
    is(write_some($client, $request), length($request), 'client writes the HTTP request');
    is(read_some($server, length($request)), $request, 'server reads the HTTP request over TLS');

    my $body = "\x00\xff" . ('x' x 4094);
    my $payload = "HTTP/1.1 200 OK\r\nContent-Length: " . length($body) . "\r\n\r\n" . $body;
    is(write_some($server, $payload), length($payload), 'server writes the HTTPS response');
    is(read_some($client, 1), 'H', 'read a prefix of one record');
    is($client->pending, length($payload) - 1, 'decrypted remainder is pending');
    is(read_some($client, length($payload)), substr($payload, 1), 'read the rest of the HTTPS response');
    close $server;
    is(read_some($client, 1), '', 'peer close delivers EOF');
};

for my $negative (
    ['hostname mismatch', $root, 'wrong.example'],
    ['untrusted issuer', "$fixtures/verify-ca.cert.pem", $host],
) {
    my ($label, $ca, $identity) = @$negative;
    subtest $label => sub {
        my ($client, $server) = tcp_pair();
        my @errors;
        my ($installed, @setup_error) = deferred_tls($client, $server, $ca, $identity, \@errors);
        ok($installed, 'deferred setup succeeds') or diag(@setup_error);
        return unless $installed;
        ok(!handshake($client, $server, \@errors, 0), 'handshake rejects verification failure');
        is(scalar @errors, 1, 'fatal error trap fires once');
        like($errors[0] // '', qr/(?:certificate|verify|hostname)/i, 'trap reports verification failure');
    };
}
done_testing();
