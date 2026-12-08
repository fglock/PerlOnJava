package Issue2339::Clean;

use strict;
use warnings;

our %EX = (not_okay => ['all']);

sub not_okay { 0 }

sub import {
    my ($package, @exports) = @_;
    my $caller = caller;
    my $options = ref($exports[-1]) eq 'HASH' ? pop @exports : {};
    $caller = $options->{-caller} if $options->{-caller};
    no strict 'refs';
    *{"${caller}::not_okay"} = \&not_okay;
    if ($options->{clean} eq 'import') {
        require Package::Stash;
        Package::Stash->new($caller)->remove_glob('not_okay');
    }
}

1;
