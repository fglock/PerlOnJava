use v5.36;
use strict;
use warnings;
use Test::More;
use feature 'class';
no warnings 'experimental::class';

class Test::FieldlessBase { }
class Test::FieldfulChild :isa(Test::FieldlessBase) {
    field $value = 'child';
    method value() { $value }
}

my $object = Test::FieldfulChild->new;
ok($object, 'fieldful child constructs through a fieldless base');
is($object->value(), 'child', 'child field is initialized on the inherited instance');

done_testing();
