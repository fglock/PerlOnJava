use strict;
use warnings;
use Test::More;
use UUID qw(unparse unparse_lower unparse_upper);

my @inputs = (
    ['short binary', 'foo', '666f6f00-0000-0000-0000-000000000000'],
    ['empty binary', '', '00000000-0000-0000-0000-000000000000'],
    ['short binary containing NUL', "F\0o", '46006f00-0000-0000-0000-000000000000'],
    ['full binary', pack('H*', '00112233445546778899aabbccddeeff'),
        '00112233-4455-4677-8899-aabbccddeeff'],
);

for my $variant (
    ['unparse', \&unparse, 0],
    ['unparse_lower', \&unparse_lower, 0],
    ['unparse_upper', \&unparse_upper, 1],
) {
    my ($name, $call, $uppercase) = @$variant;
    for my $input (@inputs) {
        my ($description, $value, $expected) = @$input;
        # Initialize the native buffer before shortening it. Native UUID
        # formats a full 16 bytes even when the string is shorter.
        my $binary = $value . ("\0" x 16);
        chop $binary for 1 .. 16;
        my $output = 'unchanged';
        $call->($binary, $output);
        is($output, $uppercase ? uc($expected) : $expected, "$name formats $description");
        is($binary, $value, "$name preserves $description");
    }

    my $output = 'unchanged';
    my $undefined;
    $call->($undefined, $output);
    is($output, 'unchanged', "$name leaves output unchanged for undef");
    my $number = 123;
    $call->($number, $output);
    is($output, 'unchanged', "$name leaves output unchanged for a number");
}

my $in_place = 'foo' . ("\0" x 16);
chop $in_place for 1 .. 16;
unparse($in_place, $in_place);
is($in_place, '666f6f00-0000-0000-0000-000000000000',
    'unparse supports the same scalar as input and output');

done_testing();
