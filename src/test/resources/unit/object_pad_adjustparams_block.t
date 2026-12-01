use strict;
use warnings;
use Test::More;

if (!eval { require Object::Pad; 1 }) {
    plan skip_all => 'Object::Pad is not installed in system Perl';
}

our ($value, $unknown_ok, $unknown_error);
my $compiled = eval q{
    use Object::Pad 0.800;

    class Test::ObjectPad::AdjustParamsBlock :strict(params) {
        ADJUSTPARAMS {
            my ($params) = @_;
            $main::value = delete $params->{param} if exists $params->{param};
        }
    }

    Test::ObjectPad::AdjustParamsBlock->new(param => 'captured');
    $unknown_ok = eval {
        Test::ObjectPad::AdjustParamsBlock->new(unknown => 'rejected');
        1;
    };
    $unknown_error = $@;
    1;
};
ok($compiled, 'ADJUSTPARAMS block compiles and runs') or diag $@;
is($value, 'captured', 'ADJUSTPARAMS can consume a constructor parameter');
ok(!$unknown_ok, ':strict(params) rejects parameters left by ADJUSTPARAMS');
like($unknown_error, qr/unknown/, 'strict parameter error names the unconsumed parameter');

done_testing();
