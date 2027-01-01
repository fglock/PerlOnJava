use strict;
use warnings;
use Test::More;
use Encode qw(encode_utf8 is_utf8);

plan tests => 5;

# 1. Anonymous sub inside a UTF-8-flagged eval string preserves UTF-8 flag on non-ASCII Latin-1 literals
my $unicode_char = "\x{f8}";
utf8::upgrade($unicode_char);
my $utf8_eval = "sub { '$unicode_char' }";
ok(is_utf8($utf8_eval), 'eval source string is UTF-8 flagged');
my $sub1 = eval $utf8_eval;
die $@ if $@;
my $res1 = $sub1->();
ok(is_utf8($res1), 'single-quoted literal in anon sub from UTF-8 eval keeps UTF-8 flag');

# 2. Double-quoted literal concatenated in anon sub from UTF-8 eval
my $utf8_eval2 = qq{sub { my \$out = ''; \$out .= "$unicode_char"; \$out }};
my $sub2 = eval $utf8_eval2;
die $@ if $@;
my $res2 = $sub2->();
ok(is_utf8($res2), 'double-quoted literal in anon sub from UTF-8 eval keeps UTF-8 flag');

# 3. Byte-escape \xf8 in a UTF-8 eval string stays unflagged
my $utf8_eval3 = 'sub { "\xf8" }';
utf8::upgrade($utf8_eval3);
my $sub3 = eval $utf8_eval3;
die $@ if $@;
my $res3 = $sub3->();
ok(!is_utf8($res3), 'hex byte escape in anon sub from UTF-8 eval stays unflagged');

# 4. Byte-string eval source keeps literal unflagged
my $byte_eval = encode_utf8("sub { '$unicode_char' }");
my $sub4 = eval $byte_eval;
die $@ if $@;
my $res4 = $sub4->();
ok(!is_utf8($res4), 'single-quoted literal in anon sub from byte-string eval stays unflagged');
