use strict;
use warnings;
use Test::More;

sub mapn (&$@) {
    my ($callback, $count, @values) = @_;
    return [$count, @values];
}

sub wrap_values {
    mapn { $_[0] } 2 => @_;
}

is_deeply(
    wrap_values('value'), [2, 'value'],
    'fat-comma arguments remain with the caller after a callback and required scalar',
);

done_testing;
