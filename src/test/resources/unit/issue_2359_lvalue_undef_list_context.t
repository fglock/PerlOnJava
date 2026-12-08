use strict;
use warnings;
use Test::More tests => 4;

sub issue_2359_implicit_undef_lvalue :lvalue { undef }
sub issue_2359_explicit_undef_lvalue :lvalue { return undef }

my $result = eval {
    (issue_2359_implicit_undef_lvalue()) = (2, 3);
    1;
};
is($@, '', 'implicit undef lvalue is accepted in list context');
is($result, 1, 'implicit undef list assignment completes');

$result = eval {
    (issue_2359_explicit_undef_lvalue()) = (2, 3);
    1;
};
is($@, '', 'explicit undef lvalue is accepted in list context');
is($result, 1, 'explicit undef list assignment completes');
