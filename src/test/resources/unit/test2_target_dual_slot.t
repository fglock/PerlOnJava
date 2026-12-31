use strict;
use warnings;

BEGIN {
    package Test2TargetSlotFixture;
    sub new { return bless {}, shift }
    $INC{'Test2TargetSlotFixture.pm'} = __FILE__;

    package Test2OtherSlotFixture;
    sub new { return bless {}, shift }
}

use Test2::V0 -target => 'Test2TargetSlotFixture';

is($CLASS, 'Test2TargetSlotFixture', 'the target importer installs the scalar slot');
is(CLASS(), 'Test2TargetSlotFixture', 'the target importer installs the constant slot');
is(ref($CLASS->new), 'Test2TargetSlotFixture', 'the scalar slot invokes the target constructor');

$CLASS = 'Test2OtherSlotFixture';
is(ref($CLASS->new), 'Test2OtherSlotFixture', 'the scalar slot remains writable');
is(CLASS(), 'Test2TargetSlotFixture', 'writing the scalar slot does not replace the constant');

done_testing();
