use strict;
use warnings;
use Test::More;

sub integer (;$$) { 1 }
sub random_ok (&$;@) {
    my ($check, $generator, @options) = @_;
    return [$check->(), $generator, @options];
}

my $result = random_ok { 1 } integer, shots => 0;
is_deeply(
    $result, [1, 1, 'shots', 0],
    'fat-comma options remain arguments to the enclosing callback call',
);

done_testing;
