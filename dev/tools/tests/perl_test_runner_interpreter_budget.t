use strict;
use warnings;

use FindBin;
use Test::More;
use lib "$FindBin::Bin/../lib";
use PerlTestRunner::Scheduler qw(
    duration_priority
    effective_weight
    profile_for_test
    test_can_start
);

my $path = 'src/test/resources/unit/regex/anyof_complete_simple_fold_contract.t';
my $profile = profile_for_test($path);

is_deeply(
    $profile,
    { class => 'heavy', weight => 8 },
    'full simple-fold contract uses the whole interpreter-gate budget',
);
is(duration_priority($path), 0,
    'the long contract is admitted before shorter tests');
ok(test_can_start($profile, 8, 0, 0),
    'the contract starts when the full budget is free');
ok(!test_can_start($profile, 8, 1, 1),
    'the contract waits until competing tests finish');
is(effective_weight($profile, 5), 5,
    'the weight clamps to smaller test-runner budgets');

my $deep_eval_path = 'src/test/resources/unit/list_deep_nested_eval.t';
my $deep_eval_profile = profile_for_test($deep_eval_path);
is_deeply(
    $deep_eval_profile,
    { class => 'heavy', weight => 8 },
    'deep nested eval uses the whole interpreter-gate budget',
);
is(duration_priority($deep_eval_path), 0,
    'deep nested eval is admitted before shorter tests');

done_testing;
