use strict;
use warnings;
use Test::More;

our $CLOSE_OVERRIDE_CALLS = 0;
BEGIN {
    no warnings 'once';
    *CORE::GLOBAL::close = sub (*) {
        $CLOSE_OVERRIDE_CALLS++;
        return 17;
    };
}

sub close_through_compiled_override { close STDOUT }

delete $CORE::GLOBAL::{close};
is(close_through_compiled_override(), 17,
    'compiled bare close retains its compile-time CORE::GLOBAL override');
is($CLOSE_OVERRIDE_CALLS, 1, 'retained override was called once');

my $explicit_global_close = eval q{ no strict 'subs'; CORE::GLOBAL::close(STDOUT) };
like($@, qr/Undefined subroutine.*CORE::GLOBAL::close/,
    'explicit CORE::GLOBAL call remains undefined after deletion');

done_testing;
