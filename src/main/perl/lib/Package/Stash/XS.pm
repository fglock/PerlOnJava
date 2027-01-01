package Package::Stash::XS;

use strict;
use warnings;
use Package::Stash::PP ();

our $VERSION = '0.30';
our @ISA = qw(Package::Stash::PP);

# Module::Implementation installs direct references to the selected backend's
# symbols. Keep real entries in this stash as well as @ISA inheritance so the
# facade works with both normal Perl lookup and PerlOnJava's symbol-table path.
for my $symbol (qw(
    new name namespace add_symbol remove_glob has_symbol get_symbol
    get_or_add_symbol remove_symbol list_all_symbols
)) {
    no strict 'refs';
    *{$symbol} = \&{"Package::Stash::PP::$symbol"};
}

sub get_all_symbols {
    my ($self, $type_filter) = @_;
    return Package::Stash::PP::get_all_symbols($self, $type_filter)
        unless defined $type_filter && $type_filter eq 'HASH';

    my $namespace = $self->namespace;
    return {
        map {
            my $val = /::\z/
                ? do { no strict 'refs'; *{$namespace->{$_}}{HASH} }
                : $self->get_symbol({name => $_, type => $type_filter});
            $_ => $val;
        } $self->list_all_symbols($type_filter)
    };
}

1;

__END__

=head1 NAME

Package::Stash::XS - PerlOnJava compatibility provider

=head1 DESCRIPTION

PerlOnJava cannot load the native acceleration layer. This provider exposes
the same class API through the bundled C<Package::Stash::PP> implementation.

=cut
