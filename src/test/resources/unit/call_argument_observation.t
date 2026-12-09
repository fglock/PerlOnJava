use strict;
use warnings;
use Test::More tests => 3;

sub eval_argument { return eval '$_[0]' }
sub caller_argument { return (caller(1))[3] }
sub relay { return caller_argument() }

is(eval_argument('value'), 'value', 'string eval observes the current argument frame');
is(relay(), 'main::relay', 'a nested call observes the caller frame');

sub inherited_argument { return &eval_argument }
is(inherited_argument('inherited'), 'inherited', 'ampersand call inherits its caller arguments');
