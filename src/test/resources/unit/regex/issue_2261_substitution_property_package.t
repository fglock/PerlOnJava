use strict;
use warnings;
use FindBin;
use lib $FindBin::Bin;
use Test::More tests => 5;
use Issue2261Property;

ok(Issue2261Property::header_char('a'), 'the defining package property works in a plain match');
ok(!Issue2261Property::header_char('!'), 'the defining package match still rejects punctuation');
is(Issue2261Property::header_id('A header!'), 'a-header',
    'static substitution resolves a user property in the imported package');
is(Issue2261Property::header_id('TWO  headers. '), 'two-headers.',
    'the same call sites retain lexical property resolution on another input');
eval { Issue2261Property::unknown() };
like($@, qr/InMissingHeaderProperty/, 'a missing user property remains an error');
