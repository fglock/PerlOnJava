use strict;
use warnings;
use Time::HiRes qw(time);
my $iterations = $ENV{POJ_FOLD_ITERATIONS} || 500;
my $ok = 0;
for my $i (1 .. $iterations) {
    my $suffix = '(?#' . $i . ')';
    my $a = qr/\A(?:[f][f][i])$suffix\z/iu;
    my $b = qr/\A(?:[s][s])$suffix\z/iu;
    my $c = qr/\A(?:[\x{03B9}]\x{0308}[\x{0301}])$suffix\z/iu;
    $ok += ("\x{FB03}" =~ $a) + ("\x{00DF}" =~ $b) + ("\x{0390}" =~ $c);
}
print "matches=$ok expected=", 3 * $iterations, "\n";
die "incorrect matches\n" unless $ok == 3 * $iterations;
