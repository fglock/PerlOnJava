use strict;
use warnings;
use Scalar::Util qw(reftype);
use Test::More;

if (!eval { require Object::Pad; 1 }) {
    plan skip_all => 'Object::Pad is not installed in system Perl';
}

our $object;
my $compiled = eval q{
    use Object::Pad 0.800;

    class Test::ObjectPad::ReprKeys :repr(keys) {
        field $scalar = 'value';
        field @array = (1, 2);
        field %hash = (key => 3);

        method values { $scalar, \@array, \%hash }
    }

    $object = Test::ObjectPad::ReprKeys->new;
    1;
};
ok($compiled, ':repr(keys) class compiles') or diag $@;
is(reftype($object), 'HASH', ':repr(keys) creates a hash object');
is_deeply([$object->values], ['value', [1, 2], { key => 3 }],
    'field access uses the :repr(keys) storage slots');
is_deeply($object, {
    'Test::ObjectPad::ReprKeys/$scalar' => 'value',
    'Test::ObjectPad::ReprKeys/@array' => [1, 2],
    'Test::ObjectPad::ReprKeys/%hash' => { key => 3 },
}, ':repr(keys) exposes namespaced field keys');

done_testing();
