use strict;
use warnings;
use Test::More;

use POSIX qw(pathconf _PC_PATH_MAX);

ok(defined &POSIX::_PC_PATH_MAX, '_PC_PATH_MAX is available');
ok(_PC_PATH_MAX() > 0, '_PC_PATH_MAX supplies a selector');
my $path_max = pathconf('/', _PC_PATH_MAX());
ok(defined($path_max) && $path_max > 0,
    'pathconf returns the path limit for the root directory');

$! = 0;
my $missing = pathconf('/definitely-not-a-perlonjava-path', _PC_PATH_MAX());
ok(!defined($missing), 'pathconf reports an error for a missing path');
ok($!, 'pathconf sets errno when the path does not exist');

done_testing();
