use strict;
use warnings;
use IO::Select;
use IO::Socket::INET;
use IO::Socket::SSL;
use Scalar::Util qw(isdual);
use Test::More;

my $data = 'src/test/resources/module/Net-SSLeay/t/data';
my $listener = IO::Socket::INET->new(LocalAddr => '127.0.0.1', LocalPort => 0, Listen => 1)
    or die "listen: $!";
my $client = IO::Socket::INET->new(PeerAddr => '127.0.0.1', PeerPort => $listener->sockport)
    or die "connect: $!";
my $server = $listener->accept or die "accept: $!";
close $listener;

$server->blocking(0);
my @errors;
my $started = IO::Socket::SSL->start_SSL($server,
    SSL_server => 1,
    SSL_startHandshake => 0,
    SSL_cert_file => "$data/simple-cert.certchain.pem",
    SSL_key_file => "$data/simple-cert.key.pem",
    SSL_error_trap => sub { push @errors, $_[1] },
);
ok($started, 'configure a deferred server handshake') or BAIL_OUT('cannot start TLS');
ok(!$server->accept_SSL, 'handshake waits while the peer is idle');
is(0 + $IO::Socket::SSL::SSL_ERROR, 0 + SSL_WANT_READ, 'idle handshake reports a read wait');
is(scalar @errors, 0, 'read wait does not invoke the fatal error trap');

close $client;
ok(IO::Select->new($server)->can_read(1), 'server observes peer shutdown');
ok(!$server->accept_SSL, 'peer shutdown fails the incomplete handshake');

my $error = $IO::Socket::SSL::SSL_ERROR;
ok(isdual($error), 'fatal SSL error has numeric and string values');
my @warnings;
{
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };
    is(0 + $error, -1, 'fatal error numeric value differs from readiness codes');
    ok($error != SSL_WANT_READ && $error != SSL_WANT_WRITE, 'fatal error does not request another poll');
}
ok(length("$error") > 0, 'fatal error retains a diagnostic message');
is_deeply(\@warnings, [], 'checking the fatal error status does not warn');
is(scalar @errors, 1, 'fatal error trap fires once');
like("$errors[0]", qr/\S/, 'error trap receives a diagnostic message');

done_testing;
