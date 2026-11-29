use strict;
use warnings;
use Test::More;

sub has_element {
    return exists $_[0][$_[1]];
}

my $rows = [[undef, 'present']];
ok(has_element($rows, 0), 'nested array reference exists check accepts an existing element');
ok(!has_element($rows, 2), 'nested array reference exists check rejects a missing element');

done_testing;
