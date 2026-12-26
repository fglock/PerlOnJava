use strict;
use warnings;
use Test::More tests => 2;

is(sprintf('%.1e', 0.355), '3.5e-01', 'scientific precision tie follows Perl rounding');

my $number_with_error_style = sprintf('%.2e', 1.23) . ' +/- ' . sprintf('%.1e', 0.355);
is(
    $number_with_error_style,
    '1.23e+00 +/- 3.5e-01',
    'Number::WithError-style stringification preserves the one-digit error tie',
);
