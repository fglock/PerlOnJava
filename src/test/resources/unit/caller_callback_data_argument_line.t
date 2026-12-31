use strict;
use warnings;
use Test::More;

sub capture_line { (caller)[2] }

my $expected_hash_callback = __LINE__ + 3;
my $hash_callback = capture_line 1, {
    callback => sub { 21 }
};
is($hash_callback, $expected_hash_callback,
    'a terminal callback hash reports the completed call line');

my $expected_plain_hash = __LINE__ + 1;
my $plain_hash = capture_line 1, {
    value => 21
};
is($plain_hash, $expected_plain_hash,
    'an ordinary hash argument reports the opening line');

my $expected_parenthesized = __LINE__ + 4;
my $parenthesized = capture_line(1, {
    callback => sub { 21 }
}
);
is($parenthesized, $expected_parenthesized,
    'the closing delimiter is included for a parenthesized callback hash');

my $expected_array_callback = __LINE__ + 3;
my $array_callback = capture_line [
    sub { 21 }
];
is($array_callback, $expected_array_callback,
    'a terminal callback array reports the completed call line');

done_testing();
