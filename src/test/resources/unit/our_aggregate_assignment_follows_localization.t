use strict;
use warnings;
use Test::More;

our @values = ('outer');
our %values = (outside => 'outer');
my $outer_array = \@values;
my $outer_hash = \%values;

sub assign_values {
    @values = ('inner');
    %values = (inside => 'inner');
}

{
    local @main::values;
    local %main::values;
    assign_values();
    is_deeply(\@main::values, ['inner'], 'array assignment uses the caller-localized package slot');
    is_deeply(\%main::values, {inside => 'inner'}, 'hash assignment uses the caller-localized package slot');
    is_deeply($outer_array, ['outer'], 'array assignment leaves the outer array intact');
    is_deeply($outer_hash, {outside => 'outer'}, 'hash assignment leaves the outer hash intact');
}
is_deeply(\@values, ['outer'], 'outer array is restored after the callback');
is_deeply(\%values, {outside => 'outer'}, 'outer hash is restored after the callback');

{
    local *values;
    @values = ('another array');
    %values = (another => 'hash');
    is_deeply(\@main::values, ['another array'], 'array assignment follows localizing the whole typeglob');
    is_deeply(\%main::values, {another => 'hash'}, 'hash assignment follows localizing the whole typeglob');
    is_deeply($outer_array, ['outer'], 'whole glob localization preserves outer array data');
    is_deeply($outer_hash, {outside => 'outer'}, 'whole glob localization preserves outer hash data');
}
is_deeply(\@values, ['outer'], 'outer array is restored after localizing the glob');
is_deeply(\%values, {outside => 'outer'}, 'outer hash is restored after localizing the glob');

done_testing;
