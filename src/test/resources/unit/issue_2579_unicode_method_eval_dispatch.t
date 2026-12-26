use strict;
use warnings;
use utf8;
use Test::More tests => 2;

package Foo;
my $source = "package Foo; use utf8; sub 𝝰 { 42 }";
eval $source;
die $@ if $@;

package main;
is(Foo->𝝰, 42, 'Unicode method defined by string eval is callable');
ok(defined(&Foo::𝝰), 'Unicode method is registered under its full name');
