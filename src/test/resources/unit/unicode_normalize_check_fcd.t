use strict;
use warnings;
use Test::More;
use Unicode::Normalize qw(checkFCD FCD);

ok(checkFCD("plain text"), 'ASCII text is in FCD');
ok(checkFCD("e\x{301}"), 'canonically decomposed text is in FCD');
ok(!checkFCD("a\x{315}\x{300}"), 'out-of-order combining marks are not in FCD');
is(FCD("a\x{315}\x{300}"), "a\x{300}\x{315}", 'FCD normalizes text outside FCD');

done_testing;
