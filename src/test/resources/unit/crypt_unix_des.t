use strict;
use warnings;
use Test::More;

# Standard Unix DES crypt(3) test vectors verified against system perl
is(crypt("margle", "tI"),           "tIYAwma5mxexA", "margle with salt tI (#2518)");
is(crypt("password", "abJnggxhB/yWI"), "abJnggxhB/yWI", "password verification with full hash as salt");
is(crypt("password", "ab"),         "abJnggxhB/yWI", "password with 2-char salt ab");
is(crypt("", ".."),                 "..X8NBuQ4l6uQ", "empty password with .. salt");
is(crypt("margle", ""),             "..V3zgODA2LO2", "empty salt defaults to ..");
is(crypt("margle", "t"),            "t.urn2GsJnUsg", "1-char salt pads with .");
is(crypt("margle123456", "tI"),     "tIXiUJjXZ11r2", "password > 8 chars truncates to 8");
is(crypt("margle12", "tI"),         "tIXiUJjXZ11r2", "8-char password matches truncated >8-char");
is(crypt("password", ".1"),         ".1d2n7Q0.r54s", "salt .1");

# Non-UTF8 byte string result
my $h = crypt("margle", "tI");
ok(!utf8::is_utf8($h), "crypt returns non-UTF8 byte string");

done_testing();
