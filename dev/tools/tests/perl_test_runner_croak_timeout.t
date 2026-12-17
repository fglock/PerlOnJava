use strict;
use warnings;

use FindBin;
use Test::More;
use lib "$FindBin::Bin/../lib";
use PerlTestRunner::Timeouts qw(timeout_for_runner_test timeout_for_test);

# lib/croak.t launches one JVM per diagnostic program and needs headroom
# beyond the 600s acceptance timeout when the host is loaded.
is(timeout_for_test('perl5_t/t/lib/croak.t', 300), 1200,
    'croak receives its subprocess-matrix floor');
is(timeout_for_test('perl5_t/t/lib/croak.t', 600), 1200,
    'croak is not capped by the 600s acceptance timeout');
is(timeout_for_runner_test('perl5_t/t/lib/croak.t', 600), 1200,
    'runner applies the croak budget');
is(timeout_for_test('perl5_t/t/lib/croak.t', 2400), 2400,
    'croak preserves a larger caller timeout');
is(timeout_for_test('C:\\tree\\perl5_t\\t\\lib\\croak.t', 600), 1200,
    'croak floor recognizes Windows paths');
is(timeout_for_test('perl5_t/t/lib/common.t', 600), 600,
    'other lib tests are unchanged');
is(timeout_for_test('perl5_t/t/op/gv.t', 300), 600,
    'neighboring 600s floors are unchanged');
is(timeout_for_test('perl5_t/t/op/gv.t', 600), 600,
    'gv keeps the acceptance timeout');

done_testing;
