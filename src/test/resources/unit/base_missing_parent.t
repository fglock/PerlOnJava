use strict;
use warnings;
use Test::More;

my $loaded = eval q{
    package BaseMissingParentRegression::Child;
    use base 'BaseMissingParentRegression::Missing';
    1;
};

ok(!$loaded, 'use base rejects an empty missing parent package');
like($@, qr/BaseMissingParentRegression::Missing/,
    'use base identifies the missing parent package');

done_testing();
