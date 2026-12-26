use strict;
use warnings;
use Safe;
use Test::More;

my $compartment = Safe->new;
my $first = $compartment->reval('$marker = 41; $marker + 1');
is($first, 42, 'compartment evaluates and retains state');

is($compartment->erase, 1, 'erase clears compartment state');
my $after_erase = $compartment->reval('defined($marker) ? $marker : "cleared"');
is($after_erase, 'cleared', 'state from before erase is gone');

my $reused = $compartment->reval('$fresh = 7; $fresh * 6');
is($reused, 42, 'compartment remains usable after erase');

done_testing();
