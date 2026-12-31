use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Test::More;
use Time::HiRes qw(time);

my $data = 'src/test/resources/module/Net-SSLeay/t/data';

for my $trust (
    ['trusted chain', "$data/root-ca.cert.pem", 1],
    ['unknown issuer', "$data/verify-ca.cert.pem", 0],
) {
    my ($label, $ca, $trusted) = @$trust;
    subtest $label => sub {
        my $listener = IO::Socket::INET->new(LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 1)
            or die "listen: $!";
        my $client = IO::Socket::INET->new(PeerAddr => '127.0.0.1', PeerPort => $listener->sockport)
            or die "connect: $!";
        my $server = $listener->accept or die "accept: $!";
        close $listener;
        $server->blocking(0);
        $client->blocking(0);

        my (@client_errors, @server_errors);
        my $server_ready = IO::Socket::SSL->start_SSL($server,
            SSL_server => 1, SSL_startHandshake => 0,
            SSL_cert_file => "$data/simple-cert.certchain.pem", SSL_key_file => "$data/simple-cert.key.pem",
            SSL_error_trap => sub { push @server_errors, $_[1] },
        );
        ok($server_ready, 'server configures deferred TLS') or diag($IO::Socket::SSL::SSL_ERROR);
        my $client_ready = IO::Socket::SSL->start_SSL($client,
            SSL_startHandshake => 0, SSL_verify_mode => SSL_VERIFY_PEER,
            SSL_hostname => 'simple-cert.net-ssleay.example', SSL_ca_file => $ca,
            SSL_error_trap => sub { push @client_errors, $_[1] },
        );
        ok($client_ready, 'client configures deferred verification') or diag($IO::Socket::SSL::SSL_ERROR);
        return unless $client_ready && $server_ready;

        my @sides = ([$client, 'connect_SSL', SSL_WANT_WRITE], [$server, 'accept_SSL', SSL_WANT_READ]);
        my $deadline = time + 3;
        while (time < $deadline && !@client_errors && !@server_errors && grep { !$_->[3] } @sides) {
            for my $side (@sides) {
                my ($socket, $step, $want, $done) = @$side;
                next if $done || @client_errors || @server_errors;
                my $select = IO::Select->new($socket);
                next unless $want == SSL_WANT_READ ? $select->can_read(0) : $select->can_write(0);
                $side->[3] = $socket->$step;
                $side->[2] = $IO::Socket::SSL::SSL_ERROR;
            }
            select undef, undef, undef, 0.001;
        }
        if ($trusted) {
            ok($sides[0][3] && $sides[1][3], 'both verified handshakes complete')
                or diag(@client_errors, @server_errors);
            is_deeply(\@client_errors, [], 'client error trap stays clear');
        } else {
            ok(!$sides[0][3], 'client rejects the unknown chain');
            is(scalar @client_errors, 1, 'client error trap runs once');
            like($IO::Socket::SSL::SSL_ERROR, qr/certificate verify failed/i, 'global error identifies chain verification');
            like($client_errors[0], qr/certificate verify failed/i, 'error trap identifies chain verification');
        }
        close $client;
        close $server;
    };
}

done_testing();
