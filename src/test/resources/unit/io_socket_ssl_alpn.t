use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Test::More;
use Time::HiRes qw(time);

ok(IO::Socket::SSL->can_alpn, 'ALPN is available');
can_ok('IO::Socket::SSL', 'alpn_selected');

my $data = 'src/test/resources/module/Net-SSLeay/t/data';
my $octets = "x\xff";
for my $case (
    ['client preference', [qw(h2 http/1.1)], [qw(http/1.1 h2)], 'http/1.1'],
    ['opaque protocol identifier', [$octets, 'h2'], [$octets], $octets],
    ['no common protocol', ['h2'], ['http/1.1'], undef],
    ['peer did not offer ALPN', ['h2'], undef, undef],
) {
    my ($label, $server_protocols, $client_protocols, $expected) = @$case;
    subtest $label => sub {
        my $listener = IO::Socket::INET->new(LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 1)
            or die "listen: $!";
        my $client = IO::Socket::INET->new(PeerAddr => '127.0.0.1', PeerPort => $listener->sockport)
            or die "connect: $!";
        my $server = $listener->accept or die "accept: $!";
        close $listener;
        $server->blocking(0);
        $client->blocking(0);

        my @errors;
        my $trap = sub { push @errors, $_[1] };
        my $server_ready = IO::Socket::SSL->start_SSL($server,
            SSL_server => 1, SSL_startHandshake => 0,
            SSL_cert_file => "$data/simple-cert.certchain.pem", SSL_key_file => "$data/simple-cert.key.pem",
            SSL_alpn_protocols => $server_protocols, SSL_error_trap => $trap,
        );
        ok($server_ready, 'server configures deferred TLS') or diag($IO::Socket::SSL::SSL_ERROR);
        my $client_ready = IO::Socket::SSL->start_SSL($client,
            SSL_startHandshake => 0, SSL_verify_mode => SSL_VERIFY_PEER,
            SSL_verifycn_name => 'simple-cert.net-ssleay.example', SSL_ca_file => "$data/root-ca.cert.pem",
            SSL_alpn_protocols => $client_protocols, SSL_error_trap => $trap,
        );
        ok($client_ready, 'client configures deferred TLS') or diag($IO::Socket::SSL::SSL_ERROR);
        return unless $client_ready && $server_ready;
        is($client->alpn_selected, undef, 'no ALPN result before negotiation');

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
        ok($sides[0][3] && $sides[1][3], 'both verified handshakes complete') or diag(@errors);
        is($server->alpn_selected, $expected, 'server sees the selected identifier');
        is($client->alpn_selected, $expected, 'client sees the selected identifier');
        close $client;
        close $server;
    };
}
done_testing();
