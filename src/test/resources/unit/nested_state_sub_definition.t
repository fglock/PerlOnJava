use strict;
use warnings;
use Test::More;
use feature "lexical_subs", "state";
no warnings "experimental::lexical_subs";

is(sub {
    state sub a;
    state sub b;
    state sub c {
        sub b {
            state $x = 42;
            sub a { $x }
        }
    }
    b();
    a();
}->(), 42, 'nested state sub definition inside uncalled state sub');

sub make_nested_state_factory {
    sub {
        state sub a;
        state sub b;
        state sub c {
            sub b {
                state $x = 0;
                ++$x;
                sub a { $x }
            }
        }
        b();
        a();
    };
}

my $f1 = make_nested_state_factory();
my $f2 = make_nested_state_factory();
is($f1->(), 1, 'cloned anon sub initializes nested state sub (1)');
is($f1->(), 2, 'cloned anon sub persists nested state var');
is($f2->(), 1, 'second clone has independent nested state var');

is(sub {
    state sub a;
    state sub b {
        state sub c {
            state $x = 42;
            sub a { $x }
        }
        c();
    }
    b();
    a();
}->(), 42, 'state sub capturing intermediate state var still works when called');

{
    state $w = '';
    local $SIG{__WARN__} = sub { $w .= shift };
    use warnings 'closure';
    my $sub = sub {
        state sub a;
        sub {
            my $x;
            sub a { $x }
        }
    };
    like($w, qr/Variable "\$x" is not available at /,
        'unavailability warning preserved when state closure captures intermediate my var');
}

done_testing();
