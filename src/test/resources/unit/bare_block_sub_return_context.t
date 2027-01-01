use strict;
use warnings;
use Test::More;

sub bare_comma_return {
    {;
        123, 456
    }
}

sub bare_array_return {
    my @items = (10, 20, 30);
    {;
        @items
    }
}

my @list = bare_comma_return();
is_deeply(\@list, [123, 456], 'bare block as last statement of sub preserves list context for comma');

my $scalar = bare_comma_return();
is($scalar, 456, 'bare block as last statement of sub returns last element in scalar context');

my @arr_list = bare_array_return();
is_deeply(\@arr_list, [10, 20, 30], 'bare block as last statement of sub preserves list context for array');

my $arr_scalar = bare_array_return();
is($arr_scalar, 3, 'bare block as last statement of sub returns count in scalar context');

done_testing();
