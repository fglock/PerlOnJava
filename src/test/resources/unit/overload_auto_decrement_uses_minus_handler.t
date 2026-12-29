use strict;
use warnings;
use Test::More;

{
    package Unknown::Values::Instance;

    use overload
        '+'  => 'math',
        '-'  => 'math',
        '""' => 'to_string';

    sub new { bless {}, shift }
    sub math { die "Math cannot be performed on unknown values" }
    sub to_string { die "Attempt to coerce unknown value to a string" }
}

my $unknown = Unknown::Values::Instance->new;
my $error;

eval { $unknown--; 1 };
$error = $@;
like($error, qr/Math cannot be performed on unknown values/,
    'post-decrement dispatches through the overloaded minus handler');

eval { --$unknown; 1 };
$error = $@;
like($error, qr/Math cannot be performed on unknown values/,
    'pre-decrement dispatches through the overloaded minus handler');

done_testing();
