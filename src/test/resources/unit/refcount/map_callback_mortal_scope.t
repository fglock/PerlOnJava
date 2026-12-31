use strict;
use warnings;
use Test::More;

{
    package MapMortalsObject;

    our @destroyed;

    sub new {
        my ($class, $label) = @_;
        return bless {label => $label}, $class;
    }

    sub DESTROY {
        push @destroyed, $_[0]->{label};
    }
}

sub discard_value { return; }

sub make_result {
    my ($id) = @_;
    discard_value(MapMortalsObject->new("local $id"));
    return MapMortalsObject->new("result $id");
}

my @destroyed_before_iteration;
my @result = map {
    push @destroyed_before_iteration, [@MapMortalsObject::destroyed];
    make_result($_);
} 1, 2, 3;

is_deeply(\@destroyed_before_iteration, [[], ['local 1'], ['local 1', 'local 2']],
    'each callback releases its local object before the next iteration');
is_deeply(\@MapMortalsObject::destroyed, ['local 1', 'local 2', 'local 3'],
    'caller still owns all list-context results');
is_deeply([map {$_->{label}} @result], ['result 1', 'result 2', 'result 3'],
    'later callbacks preserved earlier results');

@result = ();
is_deeply([sort @MapMortalsObject::destroyed],
    ['local 1', 'local 2', 'local 3', 'result 1', 'result 2', 'result 3'],
    'caller releases its results when clearing the array');

done_testing;
