use strict;
use warnings;
use Test::More tests => 3;

my @received;
my $method = sub {
    @received = @_;
    return $_[0];
};
Internals::SvREADONLY($method, 1);

is(ref($method), 'CODE', 'read-only scalar still contains a code reference');
is('hello'->$method(123), 'hello', 'indirect method call invokes the code reference');
is_deeply(\@received, ['hello', 123], 'indirect call passes invocant and arguments');
