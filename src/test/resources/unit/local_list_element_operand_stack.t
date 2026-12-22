use strict;
use warnings;
use Test::More;

# `local(LIST)` containing hash elements must not leave values on the operand
# stack: an `eval` after it in the same block merges frames at its handler.
our (%h, $r);
sub f {
    my ($s, $ok);
    {
        local($h{x}, $SIG{__DIE__});
        $h{x} = 5;
        $s = eval q[1];
        $ok = eval { $s + $h{x} };
    }
    return ($s, $ok, exists $h{x} ? 'leaked' : 'restored');
}
is_deeply([f()], [1, 6, 'restored'], 'local list of elements before string eval and eval block');

done_testing;
