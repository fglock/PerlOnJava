use strict;
use warnings;
use Test::More;

our $destroyed = 0;
{
    package EvalReturnLifetime;
    sub new { bless { tokens => [] }, shift }
    sub DESTROY { ++$main::destroyed }
    sub last_index { my $self = shift; $#{ $self->{tokens} } }
}

my $object = eval { EvalReturnLifetime->new };
is($@, '', 'eval returns without error');
is($destroyed, 0, 'eval return remains alive after assignment');
is($object->last_index, -1, 'returned object retains its nested array');
is($destroyed, 0, 'returned object remains alive after a method call');
undef $object;
is($destroyed, 1, 'object is destroyed after its last owner is released');

$destroyed = 0;
my @objects = eval { (EvalReturnLifetime->new, EvalReturnLifetime->new) };
is($destroyed, 0, 'list-context eval keeps both returned objects alive');
is_deeply([map { $_->last_index } @objects], [-1, -1],
    'list-context results retain their nested arrays');
@objects = ();
is($destroyed, 2, 'list-context results are destroyed after their owners are released');
done_testing;
