use strict;
use warnings;
use Test::More;

sub last_index {
    my ($self) = @_;
    my @items = @{ $self->{items} };
    return $#items;
}

my $object = bless { items => [qw(a b c d)] }, 'Example';

is(last_index($object), 3, 'a returned array last index is a scalar value');

my @values = qw(a b c d);
$#values = 1;
is(scalar @values, 2, '$#array remains assignable as an lvalue');

done_testing();
