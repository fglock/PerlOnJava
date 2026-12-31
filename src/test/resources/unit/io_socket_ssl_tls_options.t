use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Test::More;
use Time::HiRes qw(time);

my $data = 'src/test/resources/module/Net-SSLeay/t/data';
my $aes256 = 'ECDHE-RSA-AES256-GCM-SHA384';
my $aes128 = 'ECDHE-RSA-AES128-GCM-SHA256';

sub tcp_pair {
    my $listener = IO::Socket::INET->new(LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 1)
        or die "listen: $!";
    my $client = IO::Socket::INET->new(PeerAddr => '127.0.0.1', PeerPort => $listener->sockport)
        or die "connect: $!";
    my $server = $listener->accept or die "accept: $!";
    close $listener;
    $server->blocking(0);
    $client->blocking(0);
    return ($client, $server);
}

for my $case (
    ['server cipher preference', "$aes256:$aes128", "$aes128:$aes256", 1],
    ['no common cipher', $aes256, $aes128, 0],
) {
    my ($label, $server_ciphers, $client_ciphers, $expect_success) = @$case;
    subtest $label => sub {
        my ($client, $server) = tcp_pair();
        my @errors;
        my $trap = sub { push @errors, $_[1] };
        my $server_ready = IO::Socket::SSL->start_SSL($server,
            SSL_server => 1, SSL_startHandshake => 0,
            SSL_cert_file => "$data/simple-cert.certchain.pem", SSL_key_file => "$data/simple-cert.key.pem",
            SSL_version => 'TLSv1_2', SSL_cipher_list => $server_ciphers,
            SSL_honor_cipher_order => 1, SSL_error_trap => $trap,
        );
        ok($server_ready, 'server configures deferred TLS options') or diag($IO::Socket::SSL::SSL_ERROR);
        my $client_ready = IO::Socket::SSL->start_SSL($client,
            SSL_startHandshake => 0, SSL_verify_mode => SSL_VERIFY_PEER,
            SSL_verifycn_name => 'simple-cert.net-ssleay.example', SSL_ca_file => "$data/root-ca.cert.pem",
            SSL_version => 'SSLv23:!TLSv1_3:!TLSv1_1:!TLSv1', SSL_cipher_list => $client_ciphers,
            SSL_error_trap => $trap,
        );
        ok($client_ready, 'client configures deferred TLS options') or diag($IO::Socket::SSL::SSL_ERROR);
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
            is($client->get_sslversion, 'TLSv1_2', 'client sees the requested protocol');
            is($client->get_cipher, $aes256, 'server chooses its first common cipher');
        } else {
            ok(!$sides[0][3], 'client handshake fails without a shared cipher');
            ok(@errors, 'a fatal TLS error is reported');
        }
        close $client;
        close $server;
    };
}

for my $bad (
    ['SSL_version', 'unknown-TLS-version', qr/SSL_version|TLS version/i],
    ['SSL_cipher_list', 'MISSING-CIPHER-NAME', qr/cipher list/i],
) {
    my ($option, $value, $expected_error) = @$bad;
    my ($client, $server) = tcp_pair();
    my $result = eval { IO::Socket::SSL->start_SSL($client, SSL_startHandshake => 0, $option => $value) };
    ok(!$result, "reject unsupported $option during setup");
    like($@ || $IO::Socket::SSL::SSL_ERROR, $expected_error, "report invalid $option");
    close $client;
    close $server;
}
done_testing();
