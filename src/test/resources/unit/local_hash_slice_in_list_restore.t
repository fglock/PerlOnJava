use strict;
use warnings;
use Test::More;

# A hash slice inside a parenthesized `local` list is localized as a whole:
# keys created inside the scope are gone after it.

our %h;

{ local(@h{qw(a b)}); @h{qw(a b)} = (1, 2); }
is join(',', sort keys %h), '', 'slice in local(...) removes both new keys';

%h = (a => 'keep');
{ local(@h{qw(a b)}) = (7, 8); is "$h{a}$h{b}", '78', 'values assigned inside'; }
is join(',', map "$_=$h{$_}", sort keys %h), 'a=keep', 'existing key restored, new key removed';

%h = ();
{ local(@h{qw(a b)}, $h{c}); @h{qw(a b c)} = (1, 2, 3); }
is join(',', sort keys %h), '', 'slice mixed with element in one local list';

done_testing;
