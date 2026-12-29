use strict;
use warnings;
use utf8;
use Test::More;
BEGIN {
    unless (defined &Internals::jperl_mark_pseudo_constant
            || grep { -f "$_/Text/LevenshteinXS.pm" } @INC) {
        unshift @INC, 'src/main/perl/lib';
    }
}
use Text::LevenshteinXS qw(distance);

ok(defined &main::distance, 'distance is exported');
is(distance('kitten', 'sitting'), 3, 'ASCII edit distance matches the XS API');
is(distance('café', 'cafe'), 2, 'UTF-8 byte distance matches the XS API');
is(distance('𝝰', 'α'), 4, 'supplementary Unicode characters use UTF-8 byte distance');
is(distance('é', 'è'), 1, 'same-width Unicode substitutions count once');

done_testing();
