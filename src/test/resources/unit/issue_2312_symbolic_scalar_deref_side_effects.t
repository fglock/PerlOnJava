use strict;
use warnings;
use Test::More;

no strict 'refs';
my $counter = 0;
my $value = ${++$counter};
is($counter, 1, 'expression in symbolic scalar dereference is evaluated');
is($value, undef, 'first symbolic dereference reads the numbered scalar');

"alpha=beta" =~ /(alpha)=(beta)/;
$counter = 0;
is(${++$counter}, 'alpha', 'incremented symbolic name reads first regex capture');
is(${++$counter}, 'beta', 'incremented symbolic name reads second regex capture');
is($counter, 2, 'regex capture lookup increments the name expression each time');

my $name = 1;
is(${$name}, 'alpha', 'precomputed symbolic scalar name remains supported');

done_testing();
