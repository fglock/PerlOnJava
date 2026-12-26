use strict;
use warnings;
use Test::More;
use IO::Select;

ok eof(STDIN), 'unread standard input reports EOF';
my @ready = IO::Select->new(\*STDIN)->can_read(0);
is scalar @ready, 1, 'IO::Select reports EOF input as readable';

done_testing();
