use strict;
use warnings;
use Scalar::Util qw(refaddr);
use PadWalker qw(closed_over);
use Test::More;

{
    no warnings 'shadow';
    our $value = 91;
    my $value = sub { $value };
    is($value->(), 91, 'the initializer reads the previous package binding');
    ok(!exists closed_over($value)->{'$value'}, 'the package variable does not create a lexical capture');
}

my $previous = 37;
{
    my $previous = sub { $previous };
    is($previous->(), 37, 'the initializer closes over the previous lexical binding');
    my $captured = closed_over($previous)->{'$previous'};
    is($captured && $$captured, 37, 'the indexed lexical is the outer cell');
}

my $self;
$self = sub { $self };
is(refaddr($self->()), refaddr($self), 'a later assignment still closes over the already declared cell');

{
    use feature 'refaliasing';
    no warnings qw(experimental::refaliasing shadow);
    our $aliased = 54;
    my $aliased;
    \$aliased = \$main::aliased;
    my $closure = sub { $aliased };
    my $capture = closed_over($closure)->{'$aliased'};
    ok($capture, 'a lexical alias to a package variable is captured');
    is(refaddr($capture), refaddr(\$main::aliased), 'the lexical alias still identifies the package cell');
}

done_testing;
