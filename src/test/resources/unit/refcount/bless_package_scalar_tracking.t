use strict;
use warnings;
use Test::More;

our @destroyed;
our $package_cell = {};
bless $package_cell, 'PackageScalarTracking::Late';
{
    no warnings qw(redefine once);
    *PackageScalarTracking::Late::DESTROY = sub { push @main::destroyed, 'package' };
}
undef $package_cell;
is_deeply(\@destroyed, ['package'], 'a package scalar sees a later destructor');

@destroyed = ();
our $aliased_cell = {};
{
    no warnings 'once';
    local *PackageScalarTracking::other = \$aliased_cell;
    bless $PackageScalarTracking::other, 'PackageScalarTracking::Alias';
    {
        no warnings 'redefine';
        *PackageScalarTracking::Alias::DESTROY = sub { push @main::destroyed, 'alias' };
    }
    undef $aliased_cell;
}
is_deeply(\@destroyed, ['alias'], 'a package scalar alias sees a later destructor');

done_testing();
