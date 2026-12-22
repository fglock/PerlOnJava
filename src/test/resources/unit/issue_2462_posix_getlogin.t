use strict;
use warnings;
use POSIX ();
use Test::More;

my $completed = eval { POSIX::getlogin(); 1 };
ok($completed, 'POSIX::getlogin returns without a missing internal bridge');

done_testing();
