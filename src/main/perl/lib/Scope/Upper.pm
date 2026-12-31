package Scope::Upper;

use strict;
use warnings;
use Exporter 'import';

our $VERSION = '0.35';
our @EXPORT_OK = qw(want_at reap HERE UP SCOPE);
our %EXPORT_TAGS = (
    words => [qw(HERE UP SCOPE)],
    all   => [qw(want_at reap HERE UP SCOPE)],
);

BEGIN {
    require XSLoader;
    XSLoader::load(__PACKAGE__);
}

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

C<reap> registers a callback for the exit of the current or a selected
active scope. C<SCOPE> selects a block or subroutine compiled with scope
tracking enabled. Callbacks run in void context.

Non-local control flow, dynamic localization, and the remaining context
words are currently unsupported.

=cut
