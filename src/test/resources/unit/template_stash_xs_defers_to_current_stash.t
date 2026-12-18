use strict;
use warnings;
use Test::More;

# Template::Stash::XS falls back to Template::Stash. Releases that already
# carry the corrected _assign must not have it shadowed; older ones get the
# corrected copy.
sub load_xs_with_stash_version {
    my ($version) = @_;
    delete $INC{'Template/Stash/XS.pm'};
    no warnings 'redefine';
    eval q{
        package Template::Stash;
        our $VERSION = $version;
        our $PRIVATE;
        sub _assign { 'upstream' }
        1;
    } or die $@;
    $INC{'Template/Stash.pm'} = 1;
    undef &Template::Stash::XS::_assign if defined &Template::Stash::XS::_assign;
    @Template::Stash::XS::ISA = ();
    require Template::Stash::XS;
    return Template::Stash::XS->can('_assign');
}

my $current = load_xs_with_stash_version('3.107');
is($current->(), 'upstream', 'a current Template::Stash keeps its own _assign');

my $old = load_xs_with_stash_version('3.001');
isnt($old, \&Template::Stash::_assign, 'an old Template::Stash gets the corrected _assign');

done_testing;
