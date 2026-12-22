use strict;
use warnings;
use utf8;
use Test::More;

# Multi-character folds written as literals and classes beside a literal
# delimiter, and as anchored runs of classes.
my @cases = (
    [":\x{3b9}[\x{308}]\x{301}:", ":\x{390}:", 1],
    [":[\x{3c5}][\x{313}][\x{300}]:", ":\x{1f52}:", 1],
    [":[\x{3c5}][\x{313}]\x{301}:", ":\x{1f54}:", 1],
    [":f[f]i:", ":\x{fb03}:", 1],
    [":f[f]l:", ":\x{fb04}:", 1],
    [":[\x{2bc}][n]:", ":\x{149}:", 1],
    [":[\x{3b1}]\x{342}[\x{3b9}]:", ":\x{1fb7}:", 1],
    [":\x{3b7}[\x{342}]\x{3b9}:", ":\x{1fc7}:", 1],
    ["^[s][s]\$", "\x{df}", 1],
    [":[s][s]:", ":\x{df}:", 1],
    ["^sss\$", "\x{df}", 0],
    [":s[x]:", ":\x{df}:", 0],
);
for my $case (@cases) {
    my ($pattern, $subject, $expected) = @$case;
    is(scalar($subject =~ /$pattern/iu) ? 1 : 0, $expected, "$pattern");
}
done_testing;
