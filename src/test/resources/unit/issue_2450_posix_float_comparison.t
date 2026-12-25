use strict;
use warnings;
use Test::More;
use POSIX qw(:float_h);

my $small = 1 / DBL_MAX < DBL_MIN
    ? DBL_MIN : (1 + DBL_EPSILON) / DBL_MAX;
ok($small > 0 && $small < 1, 'imported float constants can precede a comparison');
is(prototype(\&DBL_MAX), '', 'an imported float constant takes no arguments');
is(prototype(\&FLT_RADIX), '', 'another float_h export is also a constant');

done_testing;
