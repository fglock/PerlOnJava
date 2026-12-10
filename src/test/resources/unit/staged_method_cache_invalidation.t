use strict;
use warnings;
use Test::More;

{
    package StagedCacheBase;
    sub value { 10 }
}
{
    package StagedCacheOther;
    sub value { 20 }
}
{
    package StagedCacheChild;
    our @ISA = ('StagedCacheBase');
}

sub read_value { $_[0]->value() }
my $object = bless {}, 'StagedCacheChild';
is(read_value($object), 10, 'first lookup uses the inherited method');
is(read_value($object), 10, 'same call site uses its cached method');
{
    no warnings 'redefine';
    local *StagedCacheBase::value = sub { 11 };
    is(read_value($object), 11, 'localized method replaces a cached method');
}
is(read_value($object), 10, 'restoring the glob restores method dispatch');
@StagedCacheChild::ISA = ('StagedCacheOther');
is(read_value($object), 20, 'changing inheritance invalidates the cached method');
bless $object, 'StagedCacheBase';
is(read_value($object), 10, 'reblessing changes the receiver class at the same call site');

done_testing();
