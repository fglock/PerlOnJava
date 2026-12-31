#!./perl -w
use strict;
use feature 'state';
use Test::More;

{
    package DeclarationWarningFixture;
    sub maybe_warn { warnings::warnif('misc', 'warning after declaration') }
}

sub foreach_warning {
    for my $value (1) {
        return if $value == 2;
    }
    DeclarationWarningFixture::maybe_warn();
}

sub state_warning {
    state $count = 0;
    $count++;
    DeclarationWarningFixture::maybe_warn();
}

my @warnings;
local $SIG{__WARN__} = sub { push @warnings, shift };
foreach_warning();
is(scalar @warnings, 1, 'foreach declaration preserves default warning behavior');
like($warnings[0] // '', qr/^warning after declaration/, 'the foreach warning reaches its handler');

@warnings = ();
state_warning();
is(scalar @warnings, 1, 'state declaration preserves default warning behavior');
like($warnings[0] // '', qr/^warning after declaration/, 'the state warning reaches its handler');

@warnings = ();
{
    no warnings 'misc';
    for my $value (1) {
        DeclarationWarningFixture::maybe_warn() if $value;
    }
}
is_deeply(\@warnings, [], 'an explicit lexical suppression survives foreach declaration');

done_testing();
