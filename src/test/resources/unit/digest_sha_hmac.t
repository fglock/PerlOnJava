use strict;
use warnings;
use Test::More;
use Digest::SHA qw(
    hmac_sha1       hmac_sha1_hex       hmac_sha1_base64
    hmac_sha224     hmac_sha224_hex     hmac_sha224_base64
    hmac_sha256     hmac_sha256_hex     hmac_sha256_base64
    hmac_sha384     hmac_sha384_hex     hmac_sha384_base64
    hmac_sha512     hmac_sha512_hex     hmac_sha512_base64
    hmac_sha512224  hmac_sha512224_hex  hmac_sha512224_base64
    hmac_sha512256  hmac_sha512256_hex  hmac_sha512256_base64
);

# RFC 4231 Test Case 2 ("Jefe" / "what do ya want for nothing?")
my $key  = 'Jefe';
my $data = 'what do ya want for nothing?';

is(hmac_sha224_hex($data, $key),
   'a30e01098bc6dbbf45690f3a7e9e6d0f8bbea2a39e6148008fd05e44',
   'hmac_sha224_hex matches RFC 4231');
is(hmac_sha256_hex($data, $key),
   '5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843',
   'hmac_sha256_hex matches RFC 4231');
is(hmac_sha384_hex($data, $key),
   'af45d2e376484031617f78d2b58a6b1b9c7ef464f5a01b47e42ec3736322445e8e2240ca5e69e2c78b3239ecfab21649',
   'hmac_sha384_hex matches RFC 4231');
is(hmac_sha512_hex($data, $key),
   '164b7a7bfcf819e2e395fbe73b56e0a387bd64222e831fd610270cd7ea2505549758bf75c05a994a6d034f65f8f0e6fdcaeab1a34d4a6b4b636e070a38bce737',
   'hmac_sha512_hex matches RFC 4231');

# Long key (> 128-byte blocksize) to verify blocksize handling for 384/512/512224/512256
my $long_key = "\xaa" x 131;
my $msg = 'Test Using Larger Than Block-Size Key - Hash Key First';
is(hmac_sha384_hex($msg, $long_key),
   '4ece084485813e9088d2c63a041bc5b44f9ef1012a2b588f3cd11f05033ac4c60c2ef6ab4030fe8296248df163f44952',
   'hmac_sha384_hex with >128-byte key');
is(hmac_sha512_hex($msg, $long_key),
   '80b24263c7c1a3ebb71493c1dd7be8b49b46d1f41b4aeec1121b013783f8f3526b56d037e05f2598bd0fd2215d6a1e5295e64f73f63f0aec8b915a985d786598',
   'hmac_sha512_hex with >128-byte key');
is(hmac_sha512224_hex($msg, $long_key),
   '29bef8ce88b54d4226c3c7718ea9e32ace2429026f089e38cea9aeda',
   'hmac_sha512224_hex with >128-byte key (128-byte blocksize)');
is(hmac_sha512256_hex($msg, $long_key),
   '87123c45f7c537a404f8f47cdbedda1fc9bec60eeb971982ce7ef10e774e6539',
   'hmac_sha512256_hex with >128-byte key (128-byte blocksize)');

# Raw and base64 consistency for all variants
for my $pair (
    [ 'sha1',      \&hmac_sha1,      \&hmac_sha1_hex,      \&hmac_sha1_base64,      20 ],
    [ 'sha224',    \&hmac_sha224,    \&hmac_sha224_hex,    \&hmac_sha224_base64,    28 ],
    [ 'sha256',    \&hmac_sha256,    \&hmac_sha256_hex,    \&hmac_sha256_base64,    32 ],
    [ 'sha384',    \&hmac_sha384,    \&hmac_sha384_hex,    \&hmac_sha384_base64,    48 ],
    [ 'sha512',    \&hmac_sha512,    \&hmac_sha512_hex,    \&hmac_sha512_base64,    64 ],
    [ 'sha512224', \&hmac_sha512224, \&hmac_sha512224_hex, \&hmac_sha512224_base64, 28 ],
    [ 'sha512256', \&hmac_sha512256, \&hmac_sha512256_hex, \&hmac_sha512256_base64, 32 ],
) {
    my ($name, $raw_fn, $hex_fn, $b64_fn, $len) = @$pair;
    my $raw = $raw_fn->($data, $key);
    is(length($raw), $len, "$name raw length is $len");
    is(unpack('H*', $raw), $hex_fn->($data, $key), "$name raw matches hex");
    ok(length($b64_fn->($data, $key)) > 0, "$name base64 is non-empty");
}

done_testing();
