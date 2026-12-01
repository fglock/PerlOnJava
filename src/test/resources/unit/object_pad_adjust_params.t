use strict;
use warnings;
use Test::More;

if (!eval { require Object::Pad; 1 }) {
    plan skip_all => 'Object::Pad is not installed in system Perl';
}

my $source = <<'PERL';
use v5.26;
use Object::Pad 0.800 ':experimental(adjust_params)';

class Test::ObjectPad::AdjustParams :repr(HASH) :strict(params) {
    field $value :param;
    field $bounds = [];

    ADJUST :params ( :$sanity_bounds = [] ) {
        $bounds = $sanity_bounds;
    }

    method value { $value }
    method bounds { $bounds }
}

class Test::ObjectPad::MOPBase { }
class Test::ObjectPad::MOPChild :isa(Test::ObjectPad::MOPBase) { }

our %adjust_rest;
class Test::ObjectPad::AdjustRestParams :strict(params) {
    ADJUST :params ( :$one = 1, :$two = 2, %params ) {
        %adjust_rest = %params;
        %params = ();
    }
}

class Test::ObjectPad::AdjustRequiredParams {
    ADJUST :params ( :$required ) { }
}

our $provided = Test::ObjectPad::AdjustParams->new(
    value => 'provided', sanity_bounds => [2, 5]);
our $defaulted = Test::ObjectPad::AdjustParams->new(value => 'defaulted');
Test::ObjectPad::AdjustRestParams->new(one => 111, three => 3);
our $adjust_required_error;
eval { Test::ObjectPad::AdjustRequiredParams->new(); 1; };
$adjust_required_error = $@;
our $unknown_ok = eval {
    Test::ObjectPad::AdjustParams->new(value => 'unknown', unexpected => 1);
    1;
};
our $unknown_error = $@;
our $mop_name = Object::Pad::MOP::Class->for_class('Test::ObjectPad::MOPChild')->name;
our $mop_superclass = (Object::Pad::MOP::Class
    ->for_class('Test::ObjectPad::MOPChild')->superclasses)[0]->name;
PERL

our ($provided, $defaulted, $unknown_ok, $unknown_error, $mop_name, $mop_superclass);
our %adjust_rest;
our $adjust_required_error;
my $compiled = eval $source;
ok($compiled, 'ADJUST :params and :strict(params) compile') or diag $@;
if ($compiled) {
    is($provided->value, 'provided', 'field constructor parameters remain available');
    is_deeply($provided->bounds, [2, 5], 'ADJUST :params receives named constructor arguments');
    is_deeply($defaulted->bounds, [], 'ADJUST :params evaluates its default when omitted');
    is_deeply(\%adjust_rest, { three => 3 },
        'strict ADJUST :params slurpy hash consumes unrecognized constructor parameters');
    like($adjust_required_error,
        qr/^Required parameter 'required' is missing for Test::ObjectPad::AdjustRequiredParams constructor at (?:\S+|\(eval \d+\)) line \d+\./,
        'ADJUST :params rejects missing required named parameters at the constructor call site');
    ok(!$unknown_ok, ':strict(params) rejects unconsumed constructor arguments');
    like($unknown_error, qr/Unrecogni[sz]ed parameters.*unexpected/s,
        'strict parameter error identifies the unconsumed argument');
    is($mop_name, 'Test::ObjectPad::MOPChild', 'MOP class metadata reports its class name');
    is($mop_superclass, 'Test::ObjectPad::MOPBase', 'MOP class metadata reports its direct superclass');
}

if (eval { require Future; require Future::AsyncAwait; 1 }) {
    my $async_method_compiles = eval q{
        use strict;
        use Object::Pad 0.800;
        use Future::AsyncAwait;
        sub declare_sensor { 1 }
        declare_sensor reading => method => async method { $self->value };
        1;
    };
    ok($async_method_compiles, 'anonymous async method expressions compile')
        or diag $@;
}

done_testing();
