use strict;
use warnings;
use Test::More;

{
    package Local::ArrayProxy;

    sub TIEARRAY { bless [ $_[1] ], $_[0] }
    sub STORE { $_[0][0]->[$_[1]] = $_[2] }
    sub FETCH { $_[0][0]->[$_[1]] }
    sub CLEAR { @{ $_[0][0] } = () }
    sub EXTEND { }
}

my @real = ('a', 'b');
tie my @proxy, 'Local::ArrayProxy', \@real;
my $original = 'unchanged';
my $rhs = $original;

($proxy[0], $original) = (1, $rhs);

is($real[0], 1, 'assignment to a tied array works without an EXISTS method');
is($original, 'unchanged', 'the other assignment target keeps its old value');

done_testing();
