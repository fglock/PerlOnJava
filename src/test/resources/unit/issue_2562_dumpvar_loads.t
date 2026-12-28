use strict;
use warnings;
use Test::More;

require 'dumpvar.pl';

ok(defined &main::dumpValue, 'dumpvar.pl installs main::dumpValue');

done_testing();
