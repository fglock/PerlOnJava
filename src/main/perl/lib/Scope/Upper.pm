package Scope::Upper;

use strict;
use warnings;
use Exporter 'import';

our $VERSION = '0.35';
our @EXPORT_OK = qw(want_at HERE UP);
our %EXPORT_TAGS = (
    words => [qw(HERE UP)],
    all   => [qw(want_at HERE UP)],
);

# These portable context words cover caller-frame selection only. They are
# depth values, not the opaque scope identities used by the XS implementation.
sub HERE () { 0 }
sub UP   () { 1 }

sub want_at {
    my $depth = @_ ? shift : HERE;
    die "Scope::Upper::want_at expects a non-negative integer context depth\n"
        unless defined($depth) && $depth =~ /\A\d+\z/;

    # Frame zero is this function. One frame above it is the scope that called
    # want_at; each additional depth selects its caller.
    my @frame = caller($depth + 1);
    return unless @frame;
    return $frame[5];
}

1;

__END__

=head1 NAME

Scope::Upper - Partial caller-context compatibility for PerlOnJava

=head1 SUPPORTED API

C<want_at> reports the wantarray value for an enclosing caller frame. The
portable C<HERE> and C<UP> words select depth zero and one; larger non-negative
integer depths are also accepted.

The upstream scope identities are opaque and include block and eval scopes.
This implementation does not provide those identities, non-local control
flow, dynamic localization, or the rest of Scope::Upper's API.

=cut
