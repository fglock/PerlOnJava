use strict;
use warnings;
use Test::More tests => 4;

{
    package LocalCallResult;
    use overload '*{}' => sub { die "unexpected glob coercion\n" }, fallback => 1;
    sub cardinal { 6 }

    package LocalCallFactory;
    sub noun { bless {}, 'LocalCallResult' }
}

my $factory = bless {}, 'LocalCallFactory';
my $result = $factory->noun;
my $method = eval { UNIVERSAL::can($result, 'cardinal') };
is($@, '', 'UNIVERSAL::can does not request a glob when inspecting a blessed hash');
ok($method, 'the ordinary method is available');
is($method ? $result->$method() : undef, 6, 'the returned method runs on the object');
is(eval { $factory->noun->cardinal }, 6, 'object-producing method chain still works');
