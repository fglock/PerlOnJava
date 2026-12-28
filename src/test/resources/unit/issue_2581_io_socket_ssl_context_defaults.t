use strict;
use warnings;
use Test::More;
use IO::Socket::SSL qw(SSL_VERIFY_NONE SSL_VERIFY_PEER);

sub observed_verify_mode {
    my (%args) = @_;
    open my $socket, '<', __FILE__ or die "open test file: $!";
    if (IO::Socket::SSL->can('_start_ssl')) {
        bless $socket, 'IO::Socket::SSL';
        my $verify_mode;
        {
            no warnings 'redefine';
            local *IO::Socket::SSL::_start_ssl = sub {
                $verify_mode = $_[3];
                return 1;
            };
            IO::Socket::SSL->start_SSL($socket, %args)
                or return undef;
        }
        close $socket;
        return $verify_mode;
    }

    my $ssl = IO::Socket::SSL->start_SSL(
        $socket,
        SSL_startHandshake => 0,
        %args,
    ) or die "start_SSL failed: $IO::Socket::SSL::SSL_ERROR";
    my $verify_mode = ${*$ssl}{_SSL_arguments}{SSL_verify_mode};
    close $ssl;
    return $verify_mode;
}

IO::Socket::SSL::set_ctx_defaults(SSL_verify_mode => SSL_VERIFY_NONE);
is(
    observed_verify_mode(),
    SSL_VERIFY_NONE,
    'context default is used by a subsequent SSL operation',
);
is(
    observed_verify_mode(SSL_verify_mode => SSL_VERIFY_PEER),
    SSL_VERIFY_PEER,
    'per-socket verification mode overrides the context default',
);
IO::Socket::SSL::set_ctx_defaults(SSL_verify_mode => undef);

done_testing();
