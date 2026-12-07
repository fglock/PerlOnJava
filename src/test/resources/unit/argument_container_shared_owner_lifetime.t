use strict;
use warnings;
use Test::More;

# Many arguments taken from one container share one call-frame owner of that
# container. Aliasing, element lifetime, and DESTROY timing must be unchanged.

my @destroyed;
package Tracked;
sub new { bless { name => $_[1] }, $_[0] }
sub DESTROY { push @destroyed, $_[0]{name} }

package main;

sub names { return join ',', map { $_->{name} } @_ }

{
    my $list = [ map { Tracked->new("item$_") } 1 .. 4 ];
    is names(@$list), 'item1,item2,item3,item4', 'array elements are passed';
    is scalar(@destroyed), 0, 'nothing destroyed while the array is alive';
}
is_deeply [ sort @destroyed ], [qw(item1 item2 item3 item4)],
    'elements are destroyed when the array goes out of scope';

@destroyed = ();
{
    my %hash = map { ("k$_" => Tracked->new("h$_")) } 1 .. 3;
    is names(@hash{qw(k1 k2 k3)}), 'h1,h2,h3', 'hash slice arguments are passed';
    is names(values %hash) =~ tr/h//, 3, 'hash values are passed';
    is scalar(@destroyed), 0, 'nothing destroyed while the hash is alive';
}
is scalar(@destroyed), 3, 'hash values are destroyed when the hash goes out of scope';

my @arr = (1, 2, 3);
sub modify { $_ *= 10 for @_; return scalar @_ }
is modify(@arr, $arr[0]), 4, 'repeated container arguments are passed';
is_deeply \@arr, [100, 20, 30], 'aliases of repeated elements stay writable';

my @big = (1 .. 2000);
sub total { my $t = 0; $t += $_ for @_; return $t }
is total(@big, @big), 2 * 2001000, 'large argument lists from one array';

done_testing;
