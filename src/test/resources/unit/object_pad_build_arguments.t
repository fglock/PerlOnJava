use strict;
use warnings;
use Test::More;

if (!eval { require Object::Pad; 1 }) {
    plan skip_all => 'Object::Pad is not installed in system Perl';
}

our $object;
my $compiled = eval q{
    use Object::Pad 0.800;

    class Test::ObjectPad::BuildArguments {
        field @received;

        BUILD {
            @received = @_;
        }

        method received { @received }
    }

    $object = Test::ObjectPad::BuildArguments->new('first', 'second');
    1;
};
ok($compiled, 'BUILD receives positional constructor arguments') or diag $@;
is_deeply([$object->received], ['first', 'second'],
    'BUILD sees the original arguments after its implicit invocant');

done_testing();
