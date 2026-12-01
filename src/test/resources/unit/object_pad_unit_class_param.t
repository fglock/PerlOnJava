use strict;
use warnings;
use Test::More;

if (!eval { require Object::Pad; 1 }) {
    plan skip_all => 'Object::Pad is not installed in system Perl';
}

our $object;
my $compiled = eval q{
    use Object::Pad 0.800;

    class Test::ObjectPad::UnitClassParam;
    field $_name :param :reader;

    $object = Test::ObjectPad::UnitClassParam->new(name => 'unit class parameter');
    1;
};
ok($compiled, 'unit-class :param constructor compiles') or diag $@;
is($object->name, 'unit class parameter',
    'unit-class constructor accepts the external name for a leading-underscore field');

done_testing();
