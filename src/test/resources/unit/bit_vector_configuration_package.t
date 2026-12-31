use strict;
use warnings;
use Test::More;

{
    package BitVectorConfigurationConsumer;
    use Bit::Vector ();

    package Bit::Vector;
    sub configuration_from_reopened_package {
        local @CONFIG = (4, 1, 2);
        return [@CONFIG];
    }
}

is_deeply(Bit::Vector::configuration_from_reopened_package(), [4, 1, 2],
    'the Bit::Vector provider declares its configuration for strict reopeners');

done_testing();
