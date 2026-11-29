use strict;
use warnings;
use Test::More;
use Want ();

my @assigned;
my $slot = 1;
sub capture_assignment : lvalue {
    if (Want::want('LVALUE', 'ASSIGN')) {
        @assigned = Want::want('ASSIGN');
        Want::lnoreturn();
    }
    return $slot;
}

(capture_assignment()) = (7, 9);
is_deeply(\@assigned, [7, 9], 'ASSIGN returns the right-hand-side values');

my $untouched = 1;
my $scalar_assigned;
sub stop_lvalue_return : lvalue {
    $scalar_assigned = Want::want('ASSIGN');
    Want::lnoreturn();
    return $untouched;
}

my $rhs = 7;
stop_lvalue_return() = $rhs;
is($scalar_assigned, 7, 'ASSIGN returns the scalar right-hand-side value in scalar context');
is($untouched, 1, 'lnoreturn exits before assignment to the returned lvalue');

done_testing();
