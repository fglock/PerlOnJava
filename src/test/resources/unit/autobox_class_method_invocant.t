use strict;
use warnings;
use Test::More;

BEGIN {
    package autobox;
    sub import { }
    $INC{'autobox.pm'} = __FILE__;
}

BEGIN {
    package Foo;
    sub bar { "ok: $_[0]" }

    package Child;
    our @ISA = ('Foo');

    package ScalarBox;
    sub other { "scalarbox: $_[0]" }
}

use autobox SCALAR => 'ScalarBox';

sub bar { "ok: $_[0]" }
sub Builder () { "Foo" }

is(Foo->bar, 'ok: Foo', 'bareword package invocant dispatches to class method');
is(__PACKAGE__->bar, 'ok: main', '__PACKAGE__ invocant dispatches to class method under autobox');
is(Builder->bar, 'ok: Foo', 'constant sub returning class name dispatches to class method under autobox');

my $cls = 'Foo';
is($cls->bar, 'ok: Foo', 'string variable holding loaded class name dispatches to class method under autobox');

my $child = 'Child';
is($child->bar, 'ok: Child', 'string variable holding subclass with @ISA dispatches to inherited class method under autobox');

SKIP: {
    skip 'native string autobox dispatch requires PerlOnJava or installed autobox', 1
        unless $ENV{PERLONJAVA_EXECUTABLE};
    my $str = 'hello';
    is($str->other, 'scalarbox: hello', 'non-package string variable still autoboxes to SCALAR');
}

done_testing();
