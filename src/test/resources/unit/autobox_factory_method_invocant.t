use strict;
use warnings;
use Test::More;

BEGIN {
    package autobox;
    sub import { }
    $INC{'autobox.pm'} = __FILE__;
}

BEGIN {
    package Factory;
    sub from_config { 'Target' }

    package Target;
    sub run { 'class method' }

    package ScalarBox;
    sub run { 'autobox method' }
}

use autobox DEFAULT => 'ScalarBox';

is(Factory->from_config()->run, 'class method',
    'factory-returned class names use ordinary method dispatch');

done_testing();
