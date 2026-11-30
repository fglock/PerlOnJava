use strict;
use warnings;
use Test::More;

package Issue2224Tie;
sub TIEHASH { bless {}, shift }

package main;
my $result = eval q{
    use strict;
    tie %~, 'Issue2224Tie';
    1;
};
is($@, '', 'punctuation hash %~ is accepted under strict vars');
is($result, 1, 'code after the %~ declaration executes');

done_testing;
