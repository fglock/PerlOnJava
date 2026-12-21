use strict;
use warnings;
use Test::More tests => 7;

my $subject = 'abc';
pos($subject) = 0;

ok($subject =~ /\G(?=.)/gc, 'global zero-width lookahead matches at pos');
is(pos($subject), 0, 'zero-width match preserves pos');

ok(!($subject =~ /\Gz/gc), 'different global pattern fails at the same pos');
is(pos($subject), 0, '/c preserves pos after a failed different pattern');

ok(!($subject =~ /\G(?=.)/gc),
    'failed different pattern does not permit the same zero-width match again');
is(pos($subject), 0, '/c preserves pos after rejecting the repeated zero-width match');

ok($subject =~ /\Ga/gc, 'a consuming match remains available at the preserved pos');
