use strict;
use warnings;
use feature 'switch';
no warnings 'experimental::smartmatch';
use Test::More tests => 1;

my $outer = bless {}, 'Issue2577::Object';
my $callback = sub {
    given (1) {
        when (1) { return $outer }
    }
};

is($callback->(), $outer, 'given/when closure captures the outer lexical');
