use strict;
use warnings;
use Test::More;

SKIP: {
    skip 'Windows-only @INC path regression', 1 unless $^O eq 'MSWin32';
    require File::Spec::Win32;
    ok(defined(&File::Spec::Win32::catfile),
        'platform File::Spec module loads with nested bundled @INC entries');
}

done_testing;
