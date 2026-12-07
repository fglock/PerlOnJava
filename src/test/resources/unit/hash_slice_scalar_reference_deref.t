use strict;
use warnings;
use Test::More;

my $values = {};
my @keys = qw(alpha beta);
my @references = \@{$values}{@keys};

is_deeply(
    [map { ref $_ } @references],
    [qw(SCALAR SCALAR)],
    'taking references to a hash slice returns scalar references to its values',
);

${$references[0]} = 10;
${$references[1]} = 20;

is_deeply(
    $values,
    { alpha => 10, beta => 20 },
    'writing through hash-slice references updates the original slots',
);

done_testing();
