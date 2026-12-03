use strict;
use warnings;
use Test::More;

my @cases = (
    ['[f][f][i]', "\x{FB03}", 1, 'three class atoms reverse-fold to ligature'],
    ['[f][f][i]', 'ffx', 0, 'three class atoms reject a different suffix'],
    ['[s][s]', "\x{00DF}", 1, 'two class atoms reverse-fold to sharp s'],
    ['[s][s]', 'sx', 0, 'two class atoms reject a different suffix'],
    ['[\x{03B9}]\x{0308}[\x{0301}]', "\x{0390}", 1, 'mixed class and literal fold'],
    ['[\x{03B9}]\x{0308}[\x{0301}]', "\x{03B9}\x{0308}x", 0, 'mixed fold rejects a different suffix'],
);
for my $case (@cases) {
    my ($source, $subject, $expected, $description) = @$case;
    my $pattern = qr/\A(?:$source)\z/iu;
    is(!!($subject =~ $pattern), !!$expected, $description);
}
my $strict = qr/\A(?:[f][f][i])\z/iaa;
ok("\x{FB03}" !~ $strict, 'ASCII-strict mode rejects cross-boundary fold');
done_testing;
