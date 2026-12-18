package meta;

use strict;
use warnings;
use warnings::register;
BEGIN { warnings::register_categories('meta::experimental') }

# Small pure-Perl subset used by bundled CPAN modules that add methods while
# they are being loaded. XSLoader can evaluate this shim when the upstream
# meta distribution's native extension is unavailable.
sub import { }

sub get_package {
    return meta::package->get($_[0]);
}

sub get_this_package {
    my $caller = caller;
    return meta::package->get($caller);
}

package meta::package;

use strict;
use warnings;

sub get {
    my ($class, $name) = @_;
    return bless { name => $name }, $class;
}

sub name { $_[0]->{name} }

sub add_named_sub {
    my ($self, $name, $code) = @_;
    no strict 'refs';
    *{$self->{name} . '::' . $name} = $code;
    return $code;
}

sub add_method { shift->add_named_sub(@_) }

sub list_subpackages {
    my ($self) = @_;
    my $stash_name = $self->{name} . '::';
    no strict 'refs';
    return map {
        my $name = substr($_, 0, -2);
        ($name, __PACKAGE__->get($stash_name . $name));
    } grep { length($_) > 2 && /::\z/ } keys %{$stash_name};
}

1;
