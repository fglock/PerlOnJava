use strict;
use warnings;

use Scalar::Util qw(weaken);
use Test::More tests => 6;

sub scalar_result {
    my $number = 5;
    return $number + $number;
}

sub use_result_and_alias {
    my $result = scalar_result();
    $_[-1] += $result;
    return $_[-1];
}

my @arguments = (1 .. 512);
is(use_result_and_alias(@arguments), 522, 'nested scalar result preserves the original argument list');
is($arguments[-1], 522, 'original argument slot remains an alias');

sub new_reference { return { answer => scalar_result() } }
sub return_argument { return $_[0] }
my $result = return_argument(new_reference());
is($result->{answer}, 10, 'a temporary reference safely passes through an argument slot');

my $weak = $result;
weaken($weak);
my $second = return_argument($result);
undef $result;
is($weak->{answer}, 10, 'returned argument keeps the referent alive');
undef $second;
ok(!defined $weak, 'returned argument owner retires with its last destination');

sub lvalue_argument : lvalue { $_[0] }
lvalue_argument($arguments[-1]) = 21;
is($arguments[-1], 21, 'lvalue return still updates the caller slot');
