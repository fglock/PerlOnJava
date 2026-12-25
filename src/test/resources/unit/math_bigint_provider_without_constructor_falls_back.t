use strict;
use warnings;
use Test::More;

BEGIN {
    $INC{'Math/BigInt/LTM.pm'} = __FILE__;
    package Math::BigInt::LTM;
    sub import { }
}

require Math::BigInt;
Math::BigInt->import(try => 'LTM');

is(Math::BigInt->config('lib'), 'Math::BigInt::Calc',
    'provider without its native constructor is skipped');

my $number = Math::BigInt->new('123456789012345678901234567890');
is("$number", '123456789012345678901234567890',
    'default provider handles values after unavailable provider is skipped');

done_testing;
