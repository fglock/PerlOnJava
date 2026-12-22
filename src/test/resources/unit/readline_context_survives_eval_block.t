use strict;
use warnings;
use Test::More tests => 1;

my $source;
eval {
    local $/ = undef;
    $source = <DATA>;
};

my $error = eval {
    local $/ = '';
    my ($numerator, $denominator) = (420, 0);
    $numerator / $denominator;
};
like($@,
    qr/Illegal division by zero at .* line \d+, <DATA> chunk 1\.\n\z/,
    'readline context survives an eval block for a later runtime error');

__DATA__
template source
