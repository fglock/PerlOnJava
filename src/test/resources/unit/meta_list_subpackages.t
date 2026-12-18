use strict;
use warnings;
use Test::More;
use meta;
no warnings 'meta::experimental';

{
    package MetaListSubpackages::First;
    our $VALUE = 1;

    package MetaListSubpackages::First::Nested;
    our $VALUE = 2;
}

my %children = meta::get_package('MetaListSubpackages')->list_subpackages;
is_deeply([sort keys %children], ['First'],
    'list_subpackages returns only immediate child packages');
isa_ok($children{First}, 'meta::package',
    'list_subpackages returns package objects');
is($children{First}->name, 'MetaListSubpackages::First',
    'child package object has its fully qualified name');

my %nested = $children{First}->list_subpackages;
is_deeply([sort keys %nested], ['Nested'],
    'nested package enumeration stays at the requested level');
is($nested{Nested}->name, 'MetaListSubpackages::First::Nested',
    'nested package object has its fully qualified name');

done_testing();
