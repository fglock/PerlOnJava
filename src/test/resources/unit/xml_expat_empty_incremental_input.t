use strict;
use warnings;
use Test::More;
use XML::Parser;

for my $fed_empty_chunk (0, 1) {
    my $final_calls = 0;
    my $parser = XML::Parser->new(Handlers => {Final => sub { ++$final_calls }})->parse_start;
    $parser->parse_more('') if $fed_empty_chunk;
    my $ok = eval { $parser->parse_done; 1 };
    my $error = $@;

    my $label = $fed_empty_chunk ? 'one empty chunk' : 'no chunks';
    ok(!$ok, "empty document fails at EOF after $label");
    like($error, qr/no element found at line 1, column 0, byte 0/,
        "empty document reports the missing root and its position after $label");
    is($final_calls, 0, "invalid document does not run the final callback after $label");
}

my $final_calls = 0;
my $valid = XML::Parser->new(Handlers => {Final => sub { ++$final_calls }})->parse_start;
$valid->parse_more('<r/>');
my $ok = eval { $valid->parse_done; 1 };
ok($ok, 'valid document finishes normally');
is($final_calls, 1, 'valid document runs the final callback once');

done_testing;
