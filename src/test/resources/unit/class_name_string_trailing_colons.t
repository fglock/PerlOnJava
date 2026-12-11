use strict;
use warnings;
use Test::More;

# A class name given as a string keeps a trailing "::": "Other::" names the
# package whose symbols are "Other::::name", not the package Other. Only a
# bareword such as Other::->method drops the trailing "::".

package Base;
sub kind { "base" }
our $VERSION = '1.5';

package Other;
our @ISA = ('Base');
sub own { "other" }
our $VERSION = '2.5';

package main;

sub call_err {
    my ($class, $method) = @_;
    my $ok = eval { $class->$method; 1 };
    return $ok ? '' : $@;
}

like(call_err('Other::', 'own'),
    qr/^Can't locate object method "own" via package "Other::"/,
    'method call on "Other::" does not reach package Other');
like(call_err('::Other::', 'own'),
    qr/^Can't locate object method "own" via package "(?:::)?Other::"/,
    'a leading "::" is dropped but the trailing "::" is kept');
like(call_err('Other::::', 'own'),
    qr/^Can't locate object method "own" via package "Other::::"/,
    'a doubled trailing "::" is kept');
like(call_err('main::', 'own'),
    qr/^Can't locate object method "own" via package "main::"/,
    '"main::" names its own package, not main');

is(Other::->own, 'other', 'bareword Other:: still names package Other');
is(Other::->kind, 'base', 'bareword Other:: still inherits');
is('Other'->own, 'other', 'plain class string');
is('::Other'->own, 'other', 'leading "::" class string');
is('main::Other'->own, 'other', 'leading "main::" class string');

{
    no strict 'refs';
    *{"Other::::own"} = sub { "colon-package:" . $_[0] };
}
is('Other::'->own, 'colon-package:Other::',
    'method call on "Other::" finds Other::::own and passes the string');
like(call_err('Other::', 'kind'),
    qr/^Can't locate object method "kind" via package "Other::"/,
    '"Other::" does not inherit through @Other::ISA');

my $colons = 'Other::';
ok($colons->can('own'), 'can finds a method in the "Other::" package');
ok(!$colons->can('kind'), 'can does not search package Other for "Other::"');
ok(!UNIVERSAL::can('Base::', 'kind'), 'UNIVERSAL::can keeps the trailing "::"');
ok(!$colons->isa('Base'), 'isa does not use @Other::ISA for "Other::"');
ok(!$colons->isa('Other'), '"Other::" is not package Other');
ok($colons->isa('Other::'), '"Other::" isa itself');
ok(!$colons->DOES('Base'), 'DOES keeps the trailing "::"');

{
    no strict 'refs';
    ${"Other::::VERSION"} = '3.5';
}
is('Other::'->VERSION, '3.5', 'VERSION reads $Other::::VERSION');
is('Other'->VERSION, '2.5', 'VERSION of package Other is unchanged');

{
    package Auto;
    our $AUTOLOAD;
    sub AUTOLOAD { my $n = $AUTOLOAD; return if $n =~ /DESTROY$/; "auto:$n" }
    package main;
    like(call_err('Auto::', 'thing'),
        qr/^Can't locate object method "thing" via package "Auto::"/,
        'AUTOLOAD of package Auto is not used for "Auto::"');
    is('Auto'->thing, 'auto:Auto::thing', 'AUTOLOAD of package Auto for "Auto"');
}

done_testing();
