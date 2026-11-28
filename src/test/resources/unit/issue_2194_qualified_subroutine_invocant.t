use strict;
use warnings;
use Test::More tests => 1;

{
    package Regression::Type;
    sub ArrayRef {
        return bless {}, 'Regression::Type::ArrayRef';
    }

    package Regression::Type::ArrayRef;
    sub inline_check {
        return ref($_[0]) . ':' . $_[1];
    }
}

is(Regression::Type::ArrayRef->inline_check('$items'),
    'Regression::Type::ArrayRef:$items',
    'qualified function invocant is called before method dispatch');
