use strict;
use warnings;

BEGIN {
    require Test::More;
    Test::More->builder->plan(tests => 2);

    package Issue2021::TestMoreLoader;
    sub import {
        my $into = caller;
        require Test::More;
        eval "package $into; Test::More->import(); 1" or die $@;
    }
    $INC{'Issue2021/TestMoreLoader.pm'} = __FILE__;

    package main;
    Issue2021::TestMoreLoader->import();
}

Test::More::is(Test::More->builder->exported_to, 'main',
    'nested eval import records the package where Fennec loads Test::More');
Test::More::ok(main->can('ok'),
    'nested eval import exports Test::More routines to its target package');
Test::More::done_testing();
