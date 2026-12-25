use strict;
use warnings;
use Test::More tests => 8;

my $alternatives = qr/\A(?(DEFINE)(?<a>a))(?:(?<x>(?&a))|(?<x>b))\z/;
ok('a' =~ $alternatives, 'a subpattern call can finish an already-open duplicate capture');
is($+{x}, 'a', 'the first alternative publishes the named capture');
is_deeply([$1, $2, $3], [undef, 'a', undef], 'the first alternative publishes only its numbered capture');
ok('b' =~ $alternatives, 'the alternative without a subpattern call still matches');
is($+{x}, 'b', 'the second alternative publishes the named capture');
is_deeply([$1, $2, $3], [undef, undef, 'b'], 'the second alternative publishes only its numbered capture');
ok('c' !~ $alternatives, 'a subject matching neither alternative fails normally');

my $nested = qr/\A(?(DEFINE)(?<a>(?<x>a)))(?&a)(?<x>b)?\k<x>\z/;
ok('abb' =~ $nested && 'aa' !~ $nested && 'aba' !~ $nested,
    'a capture that was unset before the call cannot satisfy the outer backreference');
