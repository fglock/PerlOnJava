use strict;
use warnings;
use Test::More;

sub values_in_context { wantarray ? ('a', 'b', 'c') : 'scalar' }
sub arguments { [@_] }

is_deeply(arguments(scalar(my ($x, $y) = values_in_context())), [3],
    'scalar list assignment at file scope passes one RHS count');
is_deeply([$x, $y], ['a', 'b'], 'the declaration assigns its list values');

sub nested {
    return arguments(scalar(my ($x, $y) = values_in_context()));
}
is_deeply(nested(), [3], 'scalar list assignment inside a sub passes one RHS count');

my $count = (my ($p, $q) = values_in_context());
is($count, 3, 'a surrounding scalar assignment receives the RHS count');
is_deeply(arguments(my ($a, $b) = values_in_context()), ['a', 'b'],
    'a list context argument still passes its assigned values');

done_testing;
