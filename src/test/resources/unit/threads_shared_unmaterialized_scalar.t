use strict;
use warnings;
use Test::More;
use threads;
use threads::shared qw(share is_shared);

my $scalar_ref;
share(${$scalar_ref});
ok(is_shared($scalar_ref), 'share materializes and shares an undefined scalar reference');
${$scalar_ref} = 'shared';
is(${$scalar_ref}, 'shared', 'shared scalar accepts a value after materialization');

done_testing();
