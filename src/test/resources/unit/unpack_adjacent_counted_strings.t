use strict;
use warnings;
use Test::More;

# Adjacent counted strings where one has length 0 (e.g., Crypt::OpenToken's
# a3CCa20C/a*C/a*n/a* format) must preserve empty-string slots and keep the
# cursor aligned for subsequent fields.
my $magic   = "OTK";
my $version = 1;
my $cipher  = 2;
my $hmac    = "\x80\xff" x 10;   # 20 bytes with high-bit bytes
my $iv      = "\xaa\x55" x 8;    # 16 bytes
my $key     = "";                # 0-length counted string
my $payload = "\xde\xad\xbe\xef" x 40; # 160 bytes

my $token = pack("a3CCa20C/a*C/a*n/a*",
    $magic, $version, $cipher, $hmac, $iv, $key, $payload);

my ($u_magic, $u_ver, $u_cipher, $u_hmac, $u_iv, $u_key, $u_payload, $pos)
    = unpack("a3CCa20C/a*C/a*n/a*.", $token);

is($u_magic,   $magic,   "magic matches");
is($u_ver,     $version, "version matches");
is($u_cipher,  $cipher,  "cipher matches");
is($u_hmac,    $hmac,    "20-byte hmac with high-bit bytes matches");
is($u_iv,      $iv,      "16-byte iv matches");
is($u_key,     "",       "empty C/a* key unpacked as empty string");
is($u_payload, $payload, "160-byte n/a* payload matches");
is($pos, length($token), "final unpack cursor matches total token length");

# Adjacent zero-length C/a* fields
my ($a, $b, $c, $end) = unpack("C/a*C/a*C/a*.", "\x00\x00\x03abc");
is($a, "",  "first empty C/a*");
is($b, "",  "second empty C/a*");
is($c, "abc", "third non-empty C/a*");
is($end, 6, "cursor after adjacent empty C/a* fields");

# Empty input with C/a* returns empty list (does not invent empty string)
my @empty = unpack("C/a*", "");
is_deeply(\@empty, [], "C/a* on empty input returns empty list");

# Single zero-byte input with C/a* returns ('')
my @zero = unpack("C/a*", "\x00");
is_deeply(\@zero, [""], "C/a* on \\x00 returns ('')");

done_testing();
