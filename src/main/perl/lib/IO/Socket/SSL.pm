package IO::Socket::SSL;
use strict;
use warnings;

our $VERSION = '2.089';

use XSLoader;
XSLoader::load('IO::Socket::SSL', $VERSION);

use base qw(IO::Socket::IP);

use Carp qw(croak);
use Exporter ();

# SSL verification modes (match OpenSSL constants)
use constant SSL_VERIFY_NONE                 => 0x00;
use constant SSL_VERIFY_PEER                 => 0x01;
use constant SSL_VERIFY_FAIL_IF_NO_PEER_CERT => 0x02;
use constant SSL_VERIFY_CLIENT_ONCE          => 0x04;

# SSL non-blocking want-* state codes (match OpenSSL SSL_ERROR_WANT_* values).
# Used by Mojo::IOLoop::TLS and other clients that drive non-blocking handshakes.
use constant SSL_WANT_READ         => 2;
use constant SSL_WANT_WRITE        => 3;
use constant SSL_WANT_X509_LOOKUP  => 4;
use constant SSL_WANT_CONNECT      => 7;
use constant SSL_WANT_ACCEPT       => 8;

our $SSL_ERROR = '';
our %GLOBAL_SSL_DEFAULTS;

our @EXPORT = qw(
    SSL_WANT_READ SSL_WANT_WRITE
    SSL_VERIFY_NONE SSL_VERIFY_PEER
    SSL_VERIFY_FAIL_IF_NO_PEER_CERT SSL_VERIFY_CLIENT_ONCE
    $SSL_ERROR
);

our @EXPORT_OK = qw(
    SSL_VERIFY_NONE SSL_VERIFY_PEER
    SSL_VERIFY_FAIL_IF_NO_PEER_CERT SSL_VERIFY_CLIENT_ONCE
    SSL_WANT_READ SSL_WANT_WRITE SSL_WANT_X509_LOOKUP
    SSL_WANT_CONNECT SSL_WANT_ACCEPT set_ctx_defaults
);

our %EXPORT_TAGS = (
    ssl => [qw(SSL_VERIFY_NONE SSL_VERIFY_PEER
               SSL_VERIFY_FAIL_IF_NO_PEER_CERT SSL_VERIFY_CLIENT_ONCE
               SSL_WANT_READ SSL_WANT_WRITE SSL_WANT_X509_LOOKUP
               SSL_WANT_CONNECT SSL_WANT_ACCEPT)],
);

# inet4 is an IO::Socket::SSL import directive, not an exported symbol.
sub import {
    my $class = shift;
    my $inet4 = grep { /^inet4$/i } @_;
    @_ = grep { !/^inet4$/i } @_;
    if ($inet4) {
        require IO::Socket::INET;
        @ISA = ('IO::Socket::INET');
    }
    unshift @_, $class;
    goto &Exporter::import;
}

# Error string accessor (class method)
sub errstr { return $SSL_ERROR }

# Set defaults for SSL parameters used by subsequently created sockets.
sub set_ctx_defaults {
    my %args = @_;
    for my $key (keys %args) {
        my $ssl_key = $key;
        if ($ssl_key !~ /^SSL_/) {
            if ($ssl_key eq 'name' || $ssl_key eq 'scheme') {
                $ssl_key = "SSL_verifycn_$ssl_key";
            } elsif ($ssl_key eq 'callback' || $ssl_key eq 'mode') {
                $ssl_key = "SSL_verify_$ssl_key";
            } else {
                $ssl_key = "SSL_$ssl_key";
            }
        }
        $GLOBAL_SSL_DEFAULTS{$ssl_key} = $args{$key};
    }
}

# Provide default_ca — if we return a truthy value, LWP won't require Mozilla::CA
# Java uses its own cacerts trust store which includes standard CAs
sub default_ca {
    return 1;
}

# configure() is the main entry point, called by:
#   1. IO::Socket::SSL->new(%args) → IO::Socket->new → $self->configure(\%args)
#   2. Net::HTTPS::http_connect → $self->SUPER::configure($cnf)
# We intercept SSL_* args, do the TCP connect via SUPER, then upgrade to SSL.
sub configure {
    my ($self, $cnf) = @_;

    # Extract SSL-specific options
    my %ssl_opts;
    for my $key (keys %$cnf) {
        if ($key =~ /^SSL_/) {
            $ssl_opts{$key} = delete $cnf->{$key};
        }
    }

    # Remove options that IO::Socket::IP doesn't understand
    delete $cnf->{MultiHomed};

    # Work around PerlOnJava issue: IO::Socket::IP non-blocking connect
    # with Timeout causes "Input/output error". IO::Socket::new() already
    # extracted Timeout from args and stored it in ${*$self}{'io_socket_timeout'}.
    # Clear it so IO::Socket::IP::connect() does a simple blocking connect.
    my $timeout = delete ${*$self}{'io_socket_timeout'};
    delete $cnf->{Timeout};  # in case it's still there

    # Store SSL options on the glob
    ${*$self}{_ssl_opts} = { %GLOBAL_SSL_DEFAULTS, %ssl_opts };

    # Save the original PeerAddr/PeerHost for SNI hostname resolution
    # (peerhost() returns the IP address, not the hostname)
    ${*$self}{_ssl_peer_host} = $cnf->{PeerAddr} // $cnf->{PeerHost} // '';

    # Do TCP connect via IO::Socket::IP
    $self->SUPER::configure($cnf) or return;

    unless ($self->_upgrade) {
        close($self);
        return;
    }

    ${*$self}{'io_socket_timeout'} = $timeout;

    return $self;
}

# Perform the actual SSL handshake on an already-connected socket
sub connect_SSL {
    my ($self) = @_;
    return $self->_continue_handshake if ${*$self}{_ssl_engine};
    return $self->_start_blocking_client;
}

sub accept_SSL {
    my ($self) = @_;
    return $self->_continue_handshake;
}

sub _continue_handshake {
    my ($self) = @_;
    my $status = IO::Socket::SSL::_continue_ssl_engine($self);
    if ($status == 1) {
        $SSL_ERROR = '';
        return 1;
    }
    return if $status == SSL_WANT_READ || $status == SSL_WANT_WRITE;
    $@ = $SSL_ERROR;
    my $trap = ${*$self}{_ssl_opts}{SSL_error_trap};
    if (ref($trap) eq 'CODE' && !${*$self}{_ssl_reported_failure}++) {
        $trap->($self, $SSL_ERROR);
    }
    return;
}

sub _upgrade {
    my ($self) = @_;
    my $opts = ${*$self}{_ssl_opts};
    my $deferred = defined($opts->{SSL_startHandshake}) && !$opts->{SSL_startHandshake};
    my $server = $opts->{SSL_server} ? 1 : 0;
    my $nonblocking = IO::Socket::SSL::_is_nonblocking($self);
    return $self->_start_blocking_client unless $deferred || $server || $nonblocking;

    my $sni = $opts->{SSL_hostname} // ${*$self}{_ssl_peer_host} // '';
    my $host = $opts->{SSL_verifycn_name} // $sni;
    $host = eval { $self->peerhost } || '' if $host eq '';
    my $port = eval { $self->peerport } || 443;
    my $verify_mode = $opts->{SSL_verify_mode} // ($server ? SSL_VERIFY_NONE : SSL_VERIFY_PEER);
    my $verify_scheme = $opts->{SSL_verifycn_scheme} || 'default';
    my ($cert, $key, $ciphers) = @{$opts}{qw(SSL_cert_file SSL_key_file SSL_cipher_list)};
    if ($server) {
        # The empty server name is the default in an SNI credential map.
        $cert = $cert->{''} if ref($cert) eq 'HASH';
        $key = $key->{''} if ref($key) eq 'HASH';
        $ciphers = $ciphers->{''} if ref($ciphers) eq 'HASH';
    }
    $SSL_ERROR = '';
    return unless IO::Socket::SSL::_init_ssl_engine(
        $self, $host, $port, $verify_mode, $opts->{SSL_ca_file},
        $opts->{SSL_ca_path}, $sni, $server, $cert, $key, $verify_scheme,
        $opts->{SSL_version}, $ciphers, $opts->{SSL_honor_cipher_order}, $opts->{SSL_alpn_protocols}
    );
    ${*$self}{_ssl_engine} = 1;
    return 1 if $deferred;

    # Immediate start_SSL drives the handshake in blocking mode, even when
    # the caller supplied a nonblocking socket.
    $self->blocking(1) if $nonblocking;
    my $ok = $self->_continue_handshake;
    $self->blocking(0) if $nonblocking;
    return $ok;
}

sub _start_blocking_client {
    my ($self) = @_;
    my $ssl_opts = ${*$self}{_ssl_opts} || {};

    # Determine hostname for SNI
    my $host = $ssl_opts->{SSL_hostname}
            // $ssl_opts->{SSL_verifycn_name}
            // '';

    # Fall back to the original PeerAddr saved during configure
    if ($host eq '' || $host =~ /^[\d.]+$/ || $host =~ /:/) {
        my $saved = ${*$self}{_ssl_peer_host} // '';
        $host = $saved if $saved ne '' && $saved !~ /^[\d.]+$/ && $saved !~ /:/;
    }

    # Last resort: try peerhost (returns IP address)
    if ($host eq '') {
        $host = eval { $self->peerhost } || '';
    }

    my $port = eval { $self->peerport } || 443;

    # Determine verify mode
    my $verify_mode = $ssl_opts->{SSL_verify_mode};
    $verify_mode = SSL_VERIFY_PEER unless defined $verify_mode;

    # Check verify scheme — 'none' means no verification
    if (defined $ssl_opts->{SSL_verifycn_scheme}
        && $ssl_opts->{SSL_verifycn_scheme} eq 'none') {
        $verify_mode = SSL_VERIFY_NONE;
    }

    my $ca_file = $ssl_opts->{SSL_ca_file};
    my $ca_path = $ssl_opts->{SSL_ca_path};

    # Call into Java XS to perform the SSL upgrade
    my $ok = IO::Socket::SSL::_start_ssl(
        $self, $host, $port, $verify_mode, $ca_file, $ca_path,
        $ssl_opts->{SSL_version}, $ssl_opts->{SSL_cipher_list}, $ssl_opts->{SSL_alpn_protocols}
    );

    unless ($ok) {
        $@ = $SSL_ERROR;
        return;
    }

    # Mark as SSL
    ${*$self}{_is_ssl} = 1;

    return 1;
}

# Class method: upgrade an existing connected socket to SSL
# Used by LWP::Protocol::https for CONNECT proxy tunneling
sub start_SSL {
    my ($class, $sock, %args) = @_;

    my $original_class = ref($sock);
    bless $sock, ref($class) || $class unless $sock->isa('IO::Socket::SSL');
    ${*$sock}{_ssl_opts} = { %GLOBAL_SSL_DEFAULTS, %args };
    unless ($sock->_upgrade) {
        bless $sock, $original_class if $original_class;
        return;
    }
    return $sock;
}

# Get the negotiated cipher suite
sub get_cipher {
    my ($self) = @_;
    return IO::Socket::SSL::_get_cipher($self) || '';
}

# Get TLS protocol version
sub get_sslversion {
    my ($self) = @_;
    my $version = IO::Socket::SSL::_get_sslversion($self) || '';
    $version =~ tr/./_/;
    return $version;
}

# Get peer certificate — returns a small object with subject_name/issuer_name
sub get_peer_certificate {
    my ($self) = @_;

    my $has_cert = IO::Socket::SSL::_peer_certificate($self);
    return unless $has_cert;

    return IO::Socket::SSL::_PeerCert->new($self);
}

# peer_certificate with field selection (IO::Socket::SSL API)
sub peer_certificate {
    my ($self, $field) = @_;
    if (defined $field) {
        return IO::Socket::SSL::_peer_certificate($self, $field);
    }
    return $self->get_peer_certificate;
}

# Check if this socket is SSL-wrapped
sub is_SSL {
    my ($self) = @_;
    return IO::Socket::SSL::_is_ssl($self) ? 1 : 0;
}

# Return SSL data still in buffer (needed by Net::HTTP::Methods)
sub pending {
    my ($self) = @_;
    return IO::Socket::SSL::_pending($self) || 0;
}

sub close {
    my ($self) = @_;
    my $ok = $self->SUPER::close;
    delete @{*$self}{qw(_ssl_opts _ssl_engine _ssl_reported_failure _ssl_peer_host _is_ssl)};
    return $ok;
}

# Stop SSL on this connection (not truly supported with SSLSocket wrapping)
sub stop_SSL {
    my ($self) = @_;
    return IO::Socket::SSL::_stop_ssl($self);
}

# --- Certificate inspection helper class ---
package IO::Socket::SSL::_PeerCert;

sub new {
    my ($class, $sock) = @_;
    return bless { _sock => $sock }, $class;
}

sub subject_name {
    my ($self) = @_;
    return IO::Socket::SSL::_peer_certificate_subject($self->{_sock});
}

sub issuer_name {
    my ($self) = @_;
    return IO::Socket::SSL::_peer_certificate_issuer($self->{_sock});
}

1;

__END__

=head1 NAME

IO::Socket::SSL - PerlOnJava SSL/TLS socket implementation using javax.net.ssl

=head1 DESCRIPTION

This is a simplified IO::Socket::SSL implementation for PerlOnJava that uses
Java's javax.net.ssl (SSLSocket, SSLContext) instead of OpenSSL/Net::SSLeay.

It provides the subset of the IO::Socket::SSL API needed by LWP::Protocol::https
and Net::HTTPS.

=head1 SUPPORTED FEATURES

=over 4

=item * SSL_verify_mode (VERIFY_NONE and VERIFY_PEER)

=item * SSL_ca_file and SSL_ca_path for custom CA certificates

=item * SNI (Server Name Indication)

=item * TLSv1.2 and TLSv1.3

=item * Certificate inspection (subject, issuer, dates)

=item * start_SSL() for upgrading existing connections

=back

=cut
