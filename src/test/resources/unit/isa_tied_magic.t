use strict;
use warnings;
use Test::More;
use feature 'isa';

package BaseClass {
    sub new { bless {}, shift }
}

package DerivedClass {
    our @ISA = ('BaseClass');
}

package CustomIsa {
    sub isa { $_[1] eq 'Magic' }
}

{
    my $val;
    package TieScalarHolder {
        sub TIESCALAR { bless {}, shift }
        sub FETCH { $val }
    }

    my $x;
    tie $x, 'TieScalarHolder';

    $val = BaseClass->new();
    ok($x->isa('BaseClass'), 'tied scalar ->isa blessed class');
    ok(UNIVERSAL::isa($x, 'BaseClass'), 'tied scalar UNIVERSAL::isa blessed class');
    ok($x isa 'BaseClass', 'tied scalar infix isa blessed class');
    ok(!($x isa 'DerivedClass'), 'tied scalar infix isa unrelated class is false');

    $val = bless {}, 'DerivedClass';
    ok($x isa 'BaseClass', 'tied scalar infix isa parent class');
    ok($x isa 'DerivedClass', 'tied scalar infix isa derived class');
    ok(UNIVERSAL::isa($x, 'BaseClass'), 'tied scalar UNIVERSAL::isa parent class');

    $val = bless {}, 'CustomIsa';
    ok($x->isa('Magic'), 'tied scalar ->isa respects custom isa (true)');
    ok(!$x->isa('Other'), 'tied scalar ->isa respects custom isa (false)');

    $val = { a => 1 };
    ok(!($x isa 'HASH'), 'tied scalar unblessed hashref infix isa HASH is false');
    ok(UNIVERSAL::isa($x, 'HASH'), 'tied scalar unblessed hashref UNIVERSAL::isa HASH is true');

    $val = 1;
    ok(!($x isa 'BaseClass'), 'tied scalar non-ref infix isa is false');
    ok(!UNIVERSAL::isa($x, 'BaseClass'), 'tied scalar non-ref UNIVERSAL::isa is false');
}

done_testing();
