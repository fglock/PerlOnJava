use strict;
use warnings;
use Test::More tests => 4;
no autovivification;

sub return_one_value {
    return [];
}

sub count_keys_in_missing_list_slot {
    my ($present, $missing) = return_one_value();
    return (
        scalar keys %$missing,
        defined $missing,
        [values %$missing],
        [each %$missing],
    );
}

my ($key_count, $is_defined, $values, $each) = count_keys_in_missing_list_slot();
is($key_count, 0, 'keys on an undefined lexical hash reference returns zero');
ok(!$is_defined, 'strict hash dereference does not vivify the lexical');
is_deeply($values, [], 'values on an undefined lexical hash reference is empty');
is_deeply($each, [], 'each on an undefined lexical hash reference is empty');
