use strict;
use warnings;
use utf8;
use Test::More;

our $HAVE_DANCER2;
BEGIN {
    $HAVE_DANCER2 = eval { require Dancer2; 1 } ? 1 : 0;
}

{
    package Issue2341::DancerApp;
    use if $main::HAVE_DANCER2, 'Dancer2';
    our $literal = '⚒ ⚓ ⚔ ⚕ ⚖ ⚗ ⚘ ⚙';
}

plan skip_all => 'Dancer2 is not installed' unless $HAVE_DANCER2;

is(length($Issue2341::DancerApp::literal), 15,
    'Dancer2 import preserves UTF-8 source decoding');
is(ord(substr($Issue2341::DancerApp::literal, 0, 1)), 0x2692,
    'source literal has the intended code point');
ok(utf8::is_utf8($Issue2341::DancerApp::literal),
    'source literal is Unicode flagged');

done_testing;
