use strict;
use warnings;
use Test::More;
use Scalar::Util qw(refaddr);

BEGIN {
    eval { require Mouse; require MouseX::Types::Enum; 1 }
        or plan skip_all => 'Mouse and MouseX::Types::Enum are required';
}

{
    package MouseConstructorType;
    use Mouse;
    extends 'MouseX::Types::Enum';

    has adjective => (is => 'ro');
    sub BLUE { 1, adjective => 'blue' }
    sub GREEN { 2, adjective => 'green' }

    __PACKAGE__->_build_enum;
}

is(MouseConstructorType->BLUE->adjective, 'blue', 'enum constructor preserves attributes');
is(refaddr(MouseConstructorType->GREEN), refaddr(MouseConstructorType->GREEN),
    'enumerators remain singletons');
eval { MouseConstructorType->new(id => 3) };
like($@, qr/Cannot call MouseConstructorType->new outside of MouseX::Types::Enum/,
    'the enum rejects direct external construction');

{
    package MouseConstructorParent;
    use Mouse;
    has amount => (is => 'ro');
    our @events;

    around BUILDARGS => sub {
        my ($original, $class, @args) = @_;
        my @site = caller(2);
        my @outer = caller(3);
        push @events, [$site[0], $site[1], $site[2], $outer[0], $outer[3],
            defined wantarray && !wantarray];
        return $class->$original(@args);
    };

    sub BUILD { push @events, 'parent' }
}
{
    package MouseConstructorChild;
    use Mouse;
    extends 'MouseConstructorParent';
    sub BUILD { push @MouseConstructorParent::events, 'child' }
}
{
    package MouseConstructorCallSite;
    our $new_line = __LINE__ + 1;
    sub construct { MouseConstructorChild->new(@_) }
}
{
    my $value = MouseConstructorCallSite::construct({ amount => 42 });
    is($value->amount, 42, 'constructor accepts the original hash reference');
    is_deeply(\@MouseConstructorParent::events,
        [[ 'MouseConstructorCallSite', __FILE__, $MouseConstructorCallSite::new_line,
            'main', 'MouseConstructorCallSite::construct', 1 ], 'parent', 'child'],
        'BUILDARGS sees the real caller in scalar context and BUILD runs parent first');
}
{
    package MouseConstructorInvalid;
    use Mouse;
    sub BUILDARGS { return [] }
}

eval { MouseConstructorInvalid->new };
like($@, qr/BUILDARGS did not return a HASH reference/, 'constructor validates BUILDARGS return');

done_testing;
