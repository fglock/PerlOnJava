use strict;
use warnings;
use feature 'declared_refs';
use feature 'refaliasing';
no warnings 'experimental::declared_refs', 'experimental::refaliasing';
use Test::More;

{
    our $scalar = 84;
    for \$scalar (\1, \2, \3) { }
    is($scalar, 84, 'foreach refalias restores the package scalar');

    our @array = (84);
    for \@array ([1], [2], [3]) { }
    is($array[0], 84, 'foreach refalias restores the package array');

    our %hash = (key => 84);
    for \%hash ({key => 1}, {key => 2}, {key => 3}) { }
    is($hash{key}, 84, 'foreach refalias restores the package hash');
}

done_testing;
