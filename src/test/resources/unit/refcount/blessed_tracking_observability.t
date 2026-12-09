use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

our @late_destroy_log;
our @late_isa_destroy_log;
our @child_destroy_log;

{
    package BTO_LateDestroy;
    sub new { bless {}, shift }
}

{
    my $object = BTO_LateDestroy->new;
    {
        no warnings qw(redefine once);
        *BTO_LateDestroy::DESTROY = sub {
            push @main::late_destroy_log, ref($_[0]);
        };
    }
    undef $object;
}
is_deeply(\@late_destroy_log, ['BTO_LateDestroy'],
    'DESTROY defined after bless is observed by an existing object');

{
    package BTO_NoDestroyBase;
}
{
    package BTO_DynamicDestroyBase;
    sub DESTROY { push @main::late_isa_destroy_log, ref($_[0]) }
}
{
    package BTO_DynamicDestroyChild;
    our @ISA = ('BTO_NoDestroyBase');
    sub new { bless {}, shift }
}
{
    my $object = BTO_DynamicDestroyChild->new;
    @BTO_DynamicDestroyChild::ISA = ('BTO_DynamicDestroyBase');
    undef $object;
}
is_deeply(\@late_isa_destroy_log, ['BTO_DynamicDestroyChild'],
    'DESTROY inherited through a runtime @ISA change is observed');

our @rebless_destroy_log;
{
    package BTO_ReblessWithoutDestroy;
    sub new { bless {}, shift }
}
{
    package BTO_ReblessWithDestroy;
    sub DESTROY { push @main::rebless_destroy_log, ref($_[0]) }
}
{
    my $object = BTO_ReblessWithoutDestroy->new;
    bless $object, 'BTO_ReblessWithDestroy';
    undef $object;
}
is_deeply(\@rebless_destroy_log, ['BTO_ReblessWithDestroy'],
    'reblessing into a destructor class activates object tracking');

{
    package BTO_NoDestroy;
    sub new { bless {}, shift }
}

my $weak;
{
    my $object = BTO_NoDestroy->new;
    $weak = $object;
    weaken($weak);
}
ok(!defined($weak), 'weak reference to an object without DESTROY is cleared');

{
    package BTO_Child;
    sub new { bless {}, shift }
    sub DESTROY { push @main::child_destroy_log, 'child' }
}
{
    package BTO_Container;
    sub new { bless { value => 'plain', count => 3, child => BTO_Child->new }, shift }
}
{
    my $container = BTO_Container->new;
}
{
    my $container = bless [ 'plain', 3, BTO_Child->new ], 'BTO_ArrayContainer';
}
{
    my $container = bless {}, 'BTO_LateChildContainer';
    $container->{child} = BTO_Child->new;
}
is_deeply(\@child_destroy_log, ['child', 'child', 'child'],
    'blessed containers release destructor-bearing children from literals and later stores');

done_testing();
