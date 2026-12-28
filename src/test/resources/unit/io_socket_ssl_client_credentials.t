use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Test::More;
use Time::HiRes qw(time);

my $data = 'src/test/resources/module/Net-SSLeay/t/data';
my $cert = "$data/simple-cert.certchain.pem";
my $key = "$data/simple-cert.key.pem";
my $root = "$data/root-ca.cert.pem";

for my $case (
    ['explicit VERIFY_NONE', SSL_VERIFY_NONE, 'http', "$data/verify-ca.cert.pem", 1],
    ['verified chain without endpoint name check', SSL_VERIFY_PEER, 'none', $root, 1],
    ['untrusted chain without endpoint name check', SSL_VERIFY_PEER, 'none',
        "$data/verify-ca.cert.pem", 0],
) {
    my ($name, $mode, $scheme, $ca, $expect_success) = @$case;
    subtest $name => sub {
        my $listener = IO::Socket::INET->new(
            LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 1,
        ) or die "listen: $!";
        my $client = IO::Socket::INET->new(
            PeerAddr => '127.0.0.1', PeerPort => $listener->sockport,
        ) or die "connect: $!";
        my $server = $listener->accept or die "accept: $!";
        close $listener;
        $server->blocking(0);
        $client->blocking(0);

        my @errors;
        my $report = sub { push @errors, $_[1] };
        my %deferred = (
            SSL_startHandshake => 0, SSL_cert_file => $cert, SSL_key_file => $key,
            SSL_error_trap => $report,
        );
        my $server_tls = IO::Socket::SSL->start_SSL($server, %deferred,
            SSL_server => 1, SSL_verify_mode => SSL_VERIFY_PEER | SSL_VERIFY_FAIL_IF_NO_PEER_CERT,
            SSL_ca_file => $root,
        );
        ok($server_tls, 'server configures deferred TLS') or diag($IO::Socket::SSL::SSL_ERROR);
        my $client_tls = IO::Socket::SSL->start_SSL($client, %deferred,
            SSL_verify_mode => $mode, SSL_verifycn_scheme => $scheme,
            SSL_hostname => '', SSL_verifycn_name => '127.0.0.1', SSL_ca_file => $ca,
        );
        ok($client_tls, 'client configures deferred TLS with credentials')
            or diag($IO::Socket::SSL::SSL_ERROR);
        return unless $client_tls && $server_tls;

        my @sides = ([$client, 'connect_SSL', SSL_WANT_WRITE], [$server, 'accept_SSL', SSL_WANT_READ]);
        my $deadline = time + 3;
        while (time < $deadline && grep { !$_->[3] } @sides) {
            for my $side (@sides) {
                my ($socket, $step, $want, $done) = @$side;
                next if $done || @errors;
                my $selector = IO::Select->new($socket);
                next unless $want == SSL_WANT_READ ? $selector->can_read(0) : $selector->can_write(0);
                $side->[3] = $socket->$step;
                $side->[2] = $IO::Socket::SSL::SSL_ERROR;
            }
            last if @errors;
            select undef, undef, undef, 0.001;
        }
        if ($expect_success) {
            ok($sides[0][3] && $sides[1][3], 'both handshakes complete') or diag(@errors);
            ok($server->peer_certificate, 'server receives the client certificate');
            is_deeply(\@errors, [], 'no fatal error trap');
        } else {
            ok(!$sides[0][3], 'client still rejects the untrusted chain');
            is(scalar @errors, 1, 'fatal error trap fires');
            like($errors[0] // '', qr/(?:certificate|verify|trust)/i, 'error reports failed trust');
        }
        close $client;
        close $server;
    };
}
done_testing();
