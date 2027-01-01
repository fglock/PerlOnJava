use strict;
use warnings;
use Test::More;

is(eval('013.4e2'), '11400', 'octal literal followed by dot and scientific number concatenates');
is($@, '', '013.4e2 compiles without error');

is(eval('013.4'), '114', 'octal literal followed by dot and digits without p-exponent concatenates');
is($@, '', '013.4 compiles without error');

is(eval('0o13.4e2'), '11400', '0o octal literal followed by dot and scientific number concatenates');
is($@, '', '0o13.4e2 compiles without error');

is(eval('0b10.1e2'), '2100', 'binary literal followed by dot and scientific number concatenates');
is($@, '', '0b10.1e2 compiles without error');

is(eval('0b10.1'), '21', 'binary literal followed by dot and digit without p-exponent concatenates');
is($@, '', '0b10.1 compiles without error');

is(eval('013.4p2'), 46, 'octal float literal with p-exponent still parses as float');
is($@, '', '013.4p2 compiles without error');

is(eval('0o13.4p2'), 46, '0o octal float literal with p-exponent still parses as float');
is($@, '', '0o13.4p2 compiles without error');

is(eval('0b10.1p2'), 10, 'binary float literal with p-exponent still parses as float');
is($@, '', '0b10.1p2 compiles without error');

done_testing();
