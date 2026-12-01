use strict;
use warnings;
use Test::More tests => 1;

BEGIN {
    package Local::ImportProbe;
    sub import { $main::import_destination = scalar caller() }
}

{
    package Local::ImportDestination;
    BEGIN { Local::ImportProbe->import }
}

is($main::import_destination, 'Local::ImportDestination',
    'caller() without a depth returns the package importing at compile time');
