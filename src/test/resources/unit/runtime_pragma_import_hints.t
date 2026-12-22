use strict;
use warnings;
use Test::More;

require strict;
require warnings;

my ($strict_before, $strict_after, $strict_mask);
my ($warnings_before, $warnings_after);
my $strict_outer = $^H;
my $warnings_outer = ${^WARNING_BITS};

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
}

import_pragmas_at_runtime();

ok(!($strict_before & $strict_mask), 'strict starts disabled in the localized scope');
ok($strict_after & $strict_mask, 'runtime strict import updates $^H in the caller scope');
is($warnings_before, '', 'warnings start disabled in the localized scope');
ok(length($warnings_after), 'runtime warnings import updates warning bits');
is($^H, $strict_outer, 'localized runtime strict import restores outer hints');
is(${^WARNING_BITS}, $warnings_outer, 'localized runtime warnings import restores outer bits');

done_testing;
