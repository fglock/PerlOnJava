use strict;
use warnings;
use Test::More;

is(({ 0x01 => 'foo' })->{0x01}, 'foo', 'hexadecimal literal key selects hash constructor');
is(({ 0b10 => 'bar' })->{2}, 'bar', 'binary literal key selects hash constructor');
is(({ 077 => 'baz' })->{63}, 'baz', 'octal literal key selects hash constructor');
is(({ 1e2 => 'qux' })->{100}, 'qux', 'scientific notation literal key selects hash constructor');
is(({ 1_000 => 'num' })->{1000}, 'num', 'underscored integer literal key selects hash constructor');

is(eval "{ 0x01 => 'foo' }->{0x01}", 'foo', 'eval parses hex literal key in hash constructor');
is($@, '', 'eval of hex-keyed hash constructor has no error');

done_testing();
