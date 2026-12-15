use strict;
use warnings;
use feature 'state';
use Test::More;

my $initializations = 0;
sub cached_value {
    state $value = ++$initializations unless $_[0];
    return $value;
}

is(cached_value(0), 1, 'state initializer runs on the first selected call');
is(cached_value(0), 1, 'state initializer stays initialized on later selected calls');
is($initializations, 1, 'initializer side effect occurs once');

done_testing();
