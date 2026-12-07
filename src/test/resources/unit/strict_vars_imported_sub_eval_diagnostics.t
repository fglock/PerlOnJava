#!/usr/bin/env perl
use strict;
use warnings;
use Test::More;

{
    package Issue2341::StrictVarsImport;
    use Exporter 'import';
    our @EXPORT = qw(var);
    sub var { 1 }
}

Issue2341::StrictVarsImport->import;

my @warnings;
my $result;
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    $result = eval q{ use strict 'vars'; $var; };
}

ok(!defined $result, 'the undeclared scalar still fails compilation');
is(scalar @warnings, 2, 'the eval calls the localized warning handler twice');
like($warnings[0], qr/Variable "\$var" is not imported/,
    'the first warning says the scalar was not imported');
like($warnings[1], qr/Did you mean &var instead/,
    'the second warning suggests the imported sub');
like($@, qr/Global symbol "\$var" requires explicit package name/,
    'the strict-vars compile error follows the warnings');

my @disabled_warnings;
{
    local $SIG{__WARN__} = sub { push @disabled_warnings, @_ };
    eval q{ no warnings 'all'; use strict 'vars'; $var; };
}
is(scalar @disabled_warnings, 0, 'disabled warnings do not call the handler');
like($@, qr/Global symbol "\$var" requires explicit package name/,
    'disabling warnings does not disable strict vars');

my @unimported_warnings;
{
    local $SIG{__WARN__} = sub { push @unimported_warnings, @_ };
    eval q{ use strict 'vars'; $missing; };
}
is(scalar @unimported_warnings, 0,
    'an undeclared scalar without a same-name imported sub has no import diagnostic');
like($@, qr/Global symbol "\$missing" requires explicit package name/,
    'the unimported control still fails strict vars');

done_testing;
