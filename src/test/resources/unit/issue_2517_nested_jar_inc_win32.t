use strict;
use warnings;
use Config;
use Test::More;

SKIP: {
    skip 'Windows-only @INC path regression', 1 unless $^O eq 'MSWin32';
    require File::Spec::Win32;
    ok(defined(&File::Spec::Win32::catfile),
        'platform File::Spec module loads with nested bundled @INC entries');
}

SKIP: {
    skip 'PerlOnJava-only virtual @INC path regression', 1
        unless $Config::Config{archname} =~ /^java-/;

    my $prefixed_jar_inc = $^O eq 'MSWin32'
        ? 'C:\\temp\\jar:PERL5LIB\\Pod'
        : '/tmp/jar:PERL5LIB/Pod';
    {
        local @INC = ($prefixed_jar_inc, @INC);
        require 'Functions.pm';
    }
    is($INC{'Functions.pm'}, "$prefixed_jar_inc/Functions.pm",
        'nested bundled @INC entry loads from the prefixed host temp path');
}

done_testing;
