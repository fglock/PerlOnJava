use strict;
use warnings;
use Test::More tests => 1;

{
    package Local::BlessedValue;
    sub blessed { ref $_[0] }
}

my $value = bless {}, 'Local::BlessedValue';
is blessed $value, 'Local::BlessedValue',
    'unparenthesized prototype argument can be an indirect method call';
