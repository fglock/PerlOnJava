use strict;
use warnings;
use utf8;
use lib 'src/test/resources/unit/lib';
use Test::More;

{
    package Issue2341::Caller;
    no utf8;
    use Issue2341::IndirectUtf8;

    our $imported_literal = "é";

    sub no_utf8_literal {
        no utf8;
        return "é";
    }
}

is(length($Issue2341::Caller::imported_literal), 1,
    'indirect utf8 import decodes a later source literal');
is(ord($Issue2341::Caller::imported_literal), 0xE9,
    'the imported source literal has the intended code point');
ok(utf8::is_utf8($Issue2341::Caller::imported_literal),
    'the imported source literal carries the Unicode flag');

my $bytes = Issue2341::Caller::no_utf8_literal();
is(length($bytes), 2, 'a nested no utf8 scope keeps source octets');
is(unpack('H*', $bytes), 'c3a9', 'the no utf8 scope preserves exact UTF-8 octets');
ok(!utf8::is_utf8($bytes), 'the no utf8 scope leaves its literal unflagged');

done_testing;
