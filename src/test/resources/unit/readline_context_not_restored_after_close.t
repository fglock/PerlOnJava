use strict;
use warnings;
use Test::More tests => 1;

my $source;
eval {
    local $/ = undef;
    $source = <DATA>;
};

sub read_and_close_other_handle {
    my $text = "other input\n";
    open my $fh, '<', \$text or die "open: $!";
    scalar <$fh>;
    close $fh or die "close: $!";
}

read_and_close_other_handle();

eval {
    local $/ = '';
    my ($numerator, $denominator) = (420, 0);
    $numerator / $denominator;
};
unlike($@, qr/<DATA>/,
    'a closed newer input handle does not restore stale DATA context');

__DATA__
template source
