use strict;
use warnings;
use Test::More;

SKIP: {
    skip 'Win32 chown behavior', 1 unless $^O eq 'MSWin32';
    is(CORE::chown(12345, 67890, 'path-that-does-not-exist', '|'), 2,
        'Win32 chown reports success without inspecting paths or IDs');
}

done_testing;
