use strict;
use warnings;
use Test::More;

use POSIX qw(setuid setgid);

$! = 0;
my $uid_result = setuid(-1);
ok(!defined($uid_result), 'setuid reports failure for the invalid uid');
ok($!, 'setuid sets errno on failure');

$! = 0;
my $gid_result = setgid(-1);
ok(!defined($gid_result), 'setgid reports failure for the invalid gid');
ok($!, 'setgid sets errno on failure');

done_testing();
