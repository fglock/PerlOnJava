use strict;
use warnings;
use Test::More;

my $character = "a\x{100}b";
my $original = $character;
ok(!utf8::downgrade($character, 1), 'fail_ok reports a wide character without throwing');
is($character, $original, 'a fail_ok downgrade leaves the input unchanged');

my $ok = eval { utf8::downgrade($character); 1 };
ok(!$ok, 'a wide character throws without fail_ok');
like($@, qr/^Wide character in subroutine entry/, 'the exception matches the Perl diagnostic');
is($character, $original, 'a throwing downgrade also leaves the input unchanged');

my $latin1 = "a\x{e9}b";
utf8::upgrade($latin1);
ok(utf8::downgrade($latin1), 'Latin-1 can be downgraded successfully');
ok(!utf8::is_utf8($latin1), 'a successful downgrade clears the UTF-8 flag');
is($latin1, "a\x{e9}b", 'the byte-representable character is unchanged');

done_testing;
