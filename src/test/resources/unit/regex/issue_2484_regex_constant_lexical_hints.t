use strict;
use warnings;
use FindBin;
use lib $FindBin::Bin;
use Test::More tests => 5;

{
    use Issue2484Constant;
    my $expanded = qr{<[MATCH=([^"\\]*)]>};
    ok('abc"def' =~ $expanded, 'a regex hook reads the lexical caller hints to expand a grammar');
    is($+{word}, 'abc', 'the expanded class stops at the quote');
    ok('a\\b' =~ $expanded, 'the expanded class matches before an escaped backslash');
    is($+{word}, 'a', 'the expanded class stops at the backslash');
}

my $literal = qr{([^"\\]*)};
'a\\b' =~ $literal;
is($1, 'a', 'an ordinary class outside the hook scope keeps its original behavior');
