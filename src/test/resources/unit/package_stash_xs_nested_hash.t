use strict;
use warnings;
use Test::More;
use Package::Stash;

{
    package Foo::NestedTest;
    our %h = (a => 1);
    our $s = 1;
}

my $root = Package::Stash->new('Foo::NestedTest');
my $handle = Package::Stash->new('Foo::NestedTest::ABC123');
$handle->add_symbol('$x', 1);

my $all = eval { $root->get_all_symbols('HASH') };
is($@, '', 'get_all_symbols("HASH") does not die on nested package entry');
is(ref($all), 'HASH', 'get_all_symbols("HASH") returns a HASH ref');
ok(exists $all->{'h'}, 'root package hash %h is present');
is_deeply($all->{'h'}, { a => 1 }, 'root package hash %h has expected contents');
ok(exists $all->{'ABC123::'}, 'nested package entry ABC123:: is present');
is(ref($all->{'ABC123::'}), 'HASH', 'nested package entry ABC123:: is a HASH ref');
ok(exists $all->{'ABC123::'}{x}, 'nested stash contains added symbol x');

done_testing();
