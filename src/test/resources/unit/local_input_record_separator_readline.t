use strict;
use warnings;
use Test::More tests => 6;
use File::Temp qw(tempfile);

my ($fh, $filename) = tempfile(UNLINK => 1);
binmode $fh;
print $fh "one\ntwo\nthree\n";
close $fh;

my $direct = do {
    open my $in, '<', $filename or die "open: $!";
    binmode $in;
    local $/ = <$in>;
};
is($direct, "one\ntwo\nthree\n", 'local $/ = <$fh> slurps entire file');

my $via_fn = do {
    open my $in, '<', $filename or die "open: $!";
    binmode $in;
    local $/ = readline($in);
};
is($via_fn, "one\ntwo\nthree\n", 'local $/ = readline($fh) slurps entire file');

my $parens = do {
    open my $in, '<', $filename or die "open: $!";
    binmode $in;
    local $/ = (<$in>);
};
is($parens, "one\ntwo\nthree\n", 'local $/ = (<$fh>) slurps entire file');

my $wrapped = do {
    open my $in, '<', $filename or die "open: $!";
    binmode $in;
    local $/ = scalar(<$in>);
};
is($wrapped, "one\n", 'local $/ = scalar(<$fh>) reads one line');

our $ord;
my $ordvar = do {
    open my $in, '<', $filename or die "open: $!";
    binmode $in;
    local $ord = <$in>;
};
is($ordvar, "one\n", 'local $ord = <$fh> reads one line');

my $slurp = do {
    open my $in, '<', $filename or die "open: $!";
    binmode $in;
    local $/;
    <$in>;
};
is($slurp, "one\ntwo\nthree\n", 'local $/; <$fh> slurps entire file');
