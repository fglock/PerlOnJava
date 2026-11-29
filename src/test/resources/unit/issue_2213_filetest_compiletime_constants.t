use strict;
use warnings;
use Test::More;

ok(-e __FILE__, '-e accepts __FILE__ as a path');
ok(-s __FILE__ > 0, '-s accepts __FILE__ as a path');

done_testing;
