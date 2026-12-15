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
my $invalid = pathconf('/', -1);
ok(!defined($invalid), 'pathconf rejects an invalid name');
ok($!, 'pathconf sets errno for an invalid name');

done_testing();
