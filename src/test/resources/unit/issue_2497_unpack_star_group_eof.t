use strict;
use warnings;
use Test::More;

is_deeply([unpack('(S/a)*', '')], [],
    'a star repeated counted group makes zero repetitions at EOF');
is_deeply([unpack('((S/a)*)1', '')], [],
    'a nested star repeated group makes zero repetitions at EOF');

my $pair = pack('S/a', 'abc');
is_deeply([unpack('(S/a)*', $pair . pack('S/a', 'xy'))], ['abc', 'xy'],
    'a star repeated group decodes complete pairs');

my $ok = eval { my @items = unpack('(S/a)2', $pair . "\x01"); 1 };
ok(!$ok && length($@), 'a finite repeated group rejects a truncated later pair');

done_testing;
