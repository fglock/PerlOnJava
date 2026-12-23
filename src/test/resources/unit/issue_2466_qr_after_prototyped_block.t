use strict;
use warnings;
use Test::More;

sub dies_ok (&;$) {
    my ($code) = @_;
    my $ok = eval { $code->(); 1 } ? 0 : 1;
    ok($ok, 'the block dies after a qr argument is parsed');
}

dies_ok { die "x" }, qr(is not);

done_testing;
