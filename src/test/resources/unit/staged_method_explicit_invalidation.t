use strict;
use warnings;
use Test::More;

{
    package ExplicitCacheBase;
    sub value { $_[1] + 10 }
}
{
    package ExplicitCacheOther;
    sub value { $_[1] + 20 }
}
{
    package ExplicitCacheChild;
    our @ISA = ('ExplicitCacheBase');
}

sub call_value { $_[0]->value($_[1]) }
my $object = bless {}, 'ExplicitCacheChild';
my $argument = 3;
is(call_value($object, $argument), 13, 'initial inherited method gets the argument');
is(call_value($object, $argument), 13, 'cached method gets the argument');
{
    no warnings 'redefine';
    local *ExplicitCacheBase::value = sub { $_[1] + 11 };
    is(call_value($object, $argument), 14, 'localized replacement invalidates the cache');
}
is(call_value($object, $argument), 13, 'restored method is called');
@ExplicitCacheChild::ISA = ('ExplicitCacheOther');
is(call_value($object, $argument), 23, 'inheritance change invalidates the cache');
bless $object, 'ExplicitCacheBase';
is(call_value($object, $argument), 13, 'reblessing changes the cached receiver class');

done_testing();
