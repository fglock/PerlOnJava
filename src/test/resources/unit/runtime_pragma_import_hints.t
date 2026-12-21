use strict;
use warnings;
use Test::More;

require strict;
require warnings;

my ($strict_before, $strict_after, $strict_mask);
my ($warnings_before, $warnings_after, $warnings_mask);

sub import_pragmas_at_runtime {
    local $^H;
    local ${^WARNING_BITS};

    $strict_before = $^H;
    strict->import();
    $strict_after = $^H;
    $strict_mask = strict::bits('refs') | strict::bits('subs') | strict::bits('vars');

    $warnings_before = ${^WARNING_BITS} || '';
    warnings->import();
    $warnings_after = ${^WARNING_BITS} || '';
    $warnings_mask = warnings::bits();
}

import_pragmas_at_runtime();

ok(!($strict_before & $strict_mask), 'strict starts disabled in the localized scope');
ok($strict_after & $strict_mask, 'runtime strict import updates $^H in the caller scope');
isnt($warnings_before, $warnings_mask, 'warnings start disabled in the localized scope');
ok($warnings_after & $warnings_mask, 'runtime warnings import updates warning bits');

done_testing;
