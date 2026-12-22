use strict;
use warnings;
use Test::More;
use FindBin;
use lib "$FindBin::Bin/fixtures";

use Issue2394::Overload;

is($Issue2394::Vars::CONFIG[0], 42,
    'use vars declarations remain available after a package change and re-entry');

done_testing();
