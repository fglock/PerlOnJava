use strict;
use warnings;
use Test::More tests => 3;

my $path = 'poj_failed_open_close_warning_missing_file';
unlink $path;
my $warning = '';
{
    no warnings 'once';
    local $SIG{__WARN__} = sub { $warning .= shift };
    $! = 0;
    ok(!open(POJ_FAILED_OPEN_CLOSE_WARNING, '<', $path),
        'open of a missing file fails');
    ok(!close(POJ_FAILED_OPEN_CLOSE_WARNING),
        'close after failed open returns false');
}
is($warning, '', 'close after failed open does not warn');
