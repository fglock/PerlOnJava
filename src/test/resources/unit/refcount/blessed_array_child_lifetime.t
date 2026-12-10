use strict;
use warnings;
use Test::More tests => 2;

our @destroyed;
{
    package BA_Child;
    sub DESTROY { push @main::destroyed, 'child' }
}
{
    package BA_Container;
    sub new { bless [], shift }
}

{
    my $container = BA_Container->new;
    push @$container, bless {}, 'BA_Child';
    is_deeply(\@destroyed, [], 'the blessed array retains its child');
}
is_deeply(\@destroyed, ['child'], 'the child is destroyed when the array is released');
