use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

our @late_destroy_log;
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
    sub new { bless { child => BTO_Child->new }, shift }
}
{
    my $container = BTO_Container->new;
}
is_deeply(\@child_destroy_log, ['child'],
    'unobserved blessed container still releases a child with DESTROY');

done_testing();
