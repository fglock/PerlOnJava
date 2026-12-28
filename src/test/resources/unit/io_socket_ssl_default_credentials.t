use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Test::More;
use Time::HiRes qw(time);

my $data = 'src/test/resources/module/Net-SSLeay/t/data';
my $listener = IO::Socket::INET->new(LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 1)
    or die "listen: $!";
my $client = IO::Socket::INET->new(PeerAddr => '127.0.0.1', PeerPort => $listener->sockport)
    or die "connect: $!";
my $server = $listener->accept or die "accept: $!";
close $listener;

$client->blocking(0);
$server->blocking(0);
my $server_fd = fileno($server);
my @errors;
my $trap = sub { push @errors, $_[1] };

my $server_ready = IO::Socket::SSL->start_SSL($server,
    SSL_server => 1, SSL_startHandshake => 0,
    SSL_cert_file => {'' => "$data/simple-cert.certchain.pem"},
    SSL_key_file => {'' => "$data/simple-cert.key.pem"},
    SSL_error_trap => $trap,
);
ok($server_ready, 'server accepts default certificate and key in SNI maps')
    or diag($IO::Socket::SSL::SSL_ERROR);

my $client_ready = IO::Socket::SSL->start_SSL($client,
    SSL_startHandshake => 0, SSL_verify_mode => SSL_VERIFY_PEER,
    SSL_verifycn_name => 'simple-cert.net-ssleay.example', SSL_ca_file => "$data/root-ca.cert.pem",
    SSL_error_trap => $trap,
);
ok($client_ready, 'client configures verification of the default certificate')
    or diag($IO::Socket::SSL::SSL_ERROR);

if ($server_ready && $client_ready) {
    is(fileno($server), $server_fd, 'credential setup preserves the descriptor');
    my @sides = ([$client, 'connect_SSL', SSL_WANT_WRITE], [$server, 'accept_SSL', SSL_WANT_READ]);
    my $deadline = time + 3;
    while (time < $deadline && !@errors && grep { !$_->[3] } @sides) {
        for my $side (@sides) {
            my ($socket, $step, $want, $done) = @$side;
            next if $done || @errors;
            my $selector = IO::Select->new($socket);
            next unless $want == SSL_WANT_READ ? $selector->can_read(0) : $selector->can_write(0);
            $side->[3] = $socket->$step;
            $side->[2] = $IO::Socket::SSL::SSL_ERROR;
        }
        select undef, undef, undef, 0.001;
    }
    ok($sides[0][3] && $sides[1][3], 'both handshakes complete');
    is_deeply(\@errors, [], 'client verifies the default certificate');
}
close $client;
close $server;
done_testing();
