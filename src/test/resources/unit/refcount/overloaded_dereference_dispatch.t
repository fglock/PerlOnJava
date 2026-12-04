use strict;
use warnings;
use Test::More;

our $fallback_calls = 0;
our $array_calls = 0;
{
    package StringOnlyArrayDereference;
    use overload
        '""' => sub { 'object' },
        nomethod => sub { ++$main::fallback_calls; return undef },
        fallback => 1;
}
{
    package ExplicitArrayDereference;
    use overload '@{}' => sub { ++$main::array_calls; return [42] }, fallback => 1;
}

my $ordinary = bless [42], 'StringOnlyArrayDereference';
my $sum = 0;
$sum += $ordinary->[0] for 1 .. 256;
is($sum, 10752, 'array dereference uses the underlying array');
is($fallback_calls, 0, 'nomethod is not called for a missing dereference overload');

my $overloaded = bless [], 'ExplicitArrayDereference';
$sum = 0;
$sum += $overloaded->[0] for 1 .. 256;
is($sum, 10752, 'the overloaded dereference result is used');
is($array_calls, 256, 'the explicit array dereference handler runs each time');

done_testing();
