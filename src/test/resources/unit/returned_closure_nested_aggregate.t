use strict;
use warnings;
use Test::More tests => 3;
use Scalar::Util qw(weaken);

my $destroyed = 0;
my $weak_value;
{
    package Local::NestedClosureValue;
    sub DESTROY { ++$destroyed }
}

sub make_nested_result {
    my $value = bless {}, 'Local::NestedClosureValue';
    $weak_value = $value;
    weaken($weak_value);
    return { callbacks => [ sub { $value } ] };
}

my $result = make_nested_result();
is($destroyed, 0, 'captured value remains alive through a nested returned closure');
is($result->{callbacks}[0]->(), $weak_value,
    'closure in a nested aggregate can still access its capture');
undef $result;
is($destroyed, 1, 'captured value is destroyed when the nested closure is released');
