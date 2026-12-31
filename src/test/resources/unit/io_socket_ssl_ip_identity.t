use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Test::More;
use Time::HiRes qw(time);

my $data = 'src/test/resources/module/Net-SSLeay/t/data';
my $root = "$data/root-ca.cert.pem";
# This fixture uses the existing simple-cert key and has an IPv4 CN
# issued by the test CA, with no subjectAltName extension.
my $cert = 'src/test/resources/fixtures/tls-ip-common-name.cert.pem';

for my $case (
    ['default', '127.0.0.1', $root, 1],
    ['http', '127.0.0.1', $root, 1],
    ['rfc2818', '127.0.0.1', $root, 0],
    ['default', '127.0.0.2', $root, 0],
    ['default', '127.0.0.1', "$data/verify-ca.cert.pem", 0],
) {
    my ($scheme, $identity, $ca, $expect_success) = @$case;
    subtest "$scheme scheme checks $identity with $ca" => sub {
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
            SSL_server => 1, SSL_startHandshake => 0, SSL_cert_file => $cert,
            SSL_key_file => "$data/simple-cert.key.pem", SSL_error_trap => $trap,
        );
        ok($server_ready, 'server configures deferred TLS') or diag($IO::Socket::SSL::SSL_ERROR);
        my $client_ready = IO::Socket::SSL->start_SSL($client,
            SSL_startHandshake => 0, SSL_verify_mode => SSL_VERIFY_PEER,
            SSL_verifycn_scheme => $scheme, SSL_verifycn_name => $identity,
            SSL_hostname => '', SSL_ca_file => $ca, SSL_error_trap => $trap,
        );
        ok($client_ready, 'client configures deferred verification')
            or diag($IO::Socket::SSL::SSL_ERROR);
        return unless $client_ready && $server_ready;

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
        if ($expect_success) {
            ok($sides[0][3] && $sides[1][3], 'both verified handshakes complete') or diag(@errors);
            is_deeply(\@errors, [], 'no fatal error trap');
        } else {
            ok(!$sides[0][3], 'client rejects the certificate');
            is(scalar @errors, 1, 'fatal error trap fires');
        }
        close $client;
        close $server;
    };
}
done_testing();
