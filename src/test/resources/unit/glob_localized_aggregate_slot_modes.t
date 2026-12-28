use strict;
use warnings;
use Scalar::Util qw(isweak refaddr weaken);
use Test::More;

our @slots = ('outer');
our %slots = (outside => 'outer');
my $outer_array = *slots{ARRAY};
my $outer_hash = *slots{HASH};

{
    local *slots;
    ok(!defined *slots{ARRAY}, 'bare local does not install an array slot');
    ok(!defined *slots{HASH}, 'bare local does not install a hash slot');
    *slots = \'value';
    ok(!defined *slots{ARRAY}, 'assigning the scalar separately leaves the array slot absent');
    ok(!defined *slots{HASH}, 'assigning the scalar separately leaves the hash slot absent');
}
{
    local *slots = \'value';
    is(refaddr(*slots{ARRAY}), refaddr($outer_array), 'scalar initialization keeps the original array');
    is(refaddr(*slots{HASH}), refaddr($outer_hash), 'scalar initialization keeps the original hash');
}
{
    local *slots = ['replacement'];
    is_deeply(*slots{ARRAY}, ['replacement'], 'array initialization installs its value');
    is(refaddr(*slots{HASH}), refaddr($outer_hash), 'array initialization keeps the original hash');
}
{
    local *slots = { inside => 'replacement' };
    is_deeply(*slots{HASH}, { inside => 'replacement' }, 'hash initialization installs its value');
    is(refaddr(*slots{ARRAY}), refaddr($outer_array), 'hash initialization keeps the original array');
}

is(refaddr(*slots{ARRAY}), refaddr($outer_array), 'restore the original array component');
is(refaddr(*slots{HASH}), refaddr($outer_hash), 'restore the original hash component');
is_deeply($outer_array, ['outer'], 'leave the original array values intact');
is_deeply($outer_hash, {outside => 'outer'}, 'leave the original hash values intact');

{
    no warnings 'once';
    *slot_alias = *slots;
    {
        local *slots;
        ok(!defined *slots{ARRAY}, 'bare localization detaches an aliased name');
        is(refaddr(*slot_alias{ARRAY}), refaddr($outer_array), 'the alias keeps its original array');
        is(refaddr(*slot_alias{HASH}), refaddr($outer_hash), 'the alias keeps its original hash');
        my $copied_alias = *slot_alias;
        is(refaddr(*{$copied_alias}{ARRAY}), refaddr($outer_array), 'a copied alias retains the original array');
        is(refaddr(*{$copied_alias}{HASH}), refaddr($outer_hash), 'a copied alias retains the original hash');
        my $direct_alias = \*slot_alias;
        is(refaddr(*{$direct_alias}{ARRAY}), refaddr($outer_array), 'a direct glob reference keeps the original array');
        is(refaddr(*{$direct_alias}{HASH}), refaddr($outer_hash), 'a direct glob reference keeps the original hash');
    }
    {
        local *slots = ['shared'];
        is_deeply(*slot_alias{ARRAY}, ['shared'], 'slot initialization through a shared glob reaches its peer');
        is(refaddr(*slot_alias{HASH}), refaddr($outer_hash), 'the peer keeps the unaffected hash slot');
    }
    is(refaddr(*slot_alias{ARRAY}), refaddr($outer_array), 'the alias also returns to the original array');
    {
        local *slots = {shared => 'hash'};
        is_deeply(*slot_alias{HASH}, {shared => 'hash'}, 'hash initialization also reaches the peer');
        is(refaddr(*slot_alias{ARRAY}), refaddr($outer_array), 'hash initialization keeps the peer array');
    }
    is(refaddr(*slot_alias{HASH}), refaddr($outer_hash), 'restore the peer hash after initialization');
}

my $named_glob = \*slots;
{
    local *$named_glob = { dynamic => 'replacement' };
    is_deeply(*slots{HASH}, { dynamic => 'replacement' }, 'a dynamic glob target accepts hash initialization');
    is(refaddr(*slots{ARRAY}), refaddr($outer_array), 'dynamic hash initialization preserves the array');
}
is(refaddr(*slots{HASH}), refaddr($outer_hash), 'dynamic localization restores the original hash');

our @held_array = ('saved array');
our %held_hash = (saved => 'hash');
my $weak_array = \@held_array;
my $weak_hash = \%held_hash;
weaken($weak_array);
weaken($weak_hash);
{
    local *held_array;
    local *held_hash = { temporary => 'value' };
    ok(isweak($weak_array), 'bare localization keeps the displaced array alive');
    ok(isweak($weak_hash), 'hash initialization keeps the displaced hash alive');
}
is(refaddr(\@held_array), refaddr($weak_array), 'restore the array retained by localization');
is(refaddr(\%held_hash), refaddr($weak_hash), 'restore the hash retained by localization');

done_testing;
