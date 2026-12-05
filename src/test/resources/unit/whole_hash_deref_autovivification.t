use strict;
use warnings;
use Test::More;

{
    my ($owner, $type);
    ($owner, %$type) = ('owner', (kind => 'hash'));
    is $owner, 'owner', 'list assignment stores the scalar target';
    is ref($type), 'HASH', 'list assignment vivifies a hash dereference target';
    is $type->{kind}, 'hash', 'list assignment stores through the vivified hash';
}

{
    my $target;
    my $reference = \%$target;
    is ref($target), 'HASH', 'hash refgen vivifies its undefined scalar target';
    $reference->{value} = 42;
    is $target->{value}, 42, 'hash refgen refers to the vivified hash';
}

{
    my $target;
    tie %$target, 'Local::TieHash';
    is ref($target), 'HASH', 'tie vivifies its undefined scalar target';
    $target->{value} = 17;
    is $target->{value}, 17, 'tied hash remains accessible through the target';
}

done_testing();

package Local::TieHash;

sub TIEHASH { bless {}, shift }
sub FETCH { $_[0]->{$_[1]} }
sub STORE { $_[0]->{$_[1]} = $_[2] }
sub EXISTS { exists $_[0]->{$_[1]} }
sub FIRSTKEY { my $self = shift; keys %$self; each %$self }
sub NEXTKEY { each %{$_[0]} }
