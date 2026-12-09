use strict;
use warnings;
use Test::More tests => 4;

sub current_value { 1 }
sub invoke_current { current_value() }

is(invoke_current(), 1, 'direct call uses the initial subroutine');
{
    no warnings 'redefine';
    *current_value = sub { 2 };
}
is(invoke_current(), 2, 'direct call observes subroutine redefinition');
{
    no warnings 'redefine';
    local *current_value = sub { 3 };
    is(invoke_current(), 3, 'direct call observes a localized subroutine');
}
is(invoke_current(), 2, 'direct call observes restoration after localization');
