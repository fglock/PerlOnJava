use strict;
use warnings;
use Test::More;

sub report_warning { warnings::warn(void => $_[0]); }

my @warnings;
{
    no warnings 'void';
    local $SIG{__WARN__} = sub { push @warnings, shift };
    warnings::warn(void => 'direct warning');
    report_warning('wrapped warning');
}

is(scalar @warnings, 2, 'warn emits even when the category is disabled');
like($warnings[0], qr/^direct warning at /, 'warn emits the payload for an explicit category');
like($warnings[1], qr/^wrapped warning at /, 'a wrapper preserves the warning payload');

eval { warnings::warn('unknown_category_fixture', 'ignored') };
like($@, qr/^Unknown warnings category 'unknown_category_fixture'/,
    'an unknown explicit category is rejected');

eval { warnings::warn({}, 'ignored') };
like($@, qr/^not an object/, 'an unblessed reference is not a warning category');

eval { &warnings::warn('void', 'ignored', 'extra') };
like($@, qr/^Usage: warnings::warn/, 'three arguments are rejected without prototype checking');

done_testing;
