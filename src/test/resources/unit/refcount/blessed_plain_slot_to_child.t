use strict;
use warnings;
use Test::More tests => 4;

our @destroyed;
{ package PlainSlotChild; sub DESTROY { push @main::destroyed, $_[0]{name} } }

{
    my $holder = bless { item => 0 }, 'PlainSlotHash';
    $holder->{item} = bless { name => 'hash' }, 'PlainSlotChild';
    is_deeply(\@destroyed, [], 'hash keeps child after replacing plain slot');
}
is_deeply(\@destroyed, ['hash'], 'hash releases child at scope exit');
{
    my $holder = bless [0], 'PlainSlotArray';
    $holder->[0] = bless { name => 'array' }, 'PlainSlotChild';
    is_deeply(\@destroyed, ['hash'], 'array keeps child after replacing plain slot');
}
is_deeply(\@destroyed, ['hash', 'array'], 'array releases child at scope exit');
