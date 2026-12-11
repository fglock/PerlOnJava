use strict;
use warnings;
use Test::More;

# warnings::enabled and warnings::fatal_enabled called at run time must use
# the caller's lexical warnings, including a block-level "no warnings" that
# disables a category the enclosing file enables.

BEGIN {
    package WarnProbe;
    $INC{'WarnProbe.pm'} = __FILE__;
    use warnings::register;
    sub state {
        return (warnings::enabled('void') ? 1 : 0)
             . (warnings::enabled('uninitialized') ? 1 : 0)
             . (warnings::fatal_enabled('void') ? 1 : 0);
    }
    sub maybe_warn { warnings::warnif('void', $_[0]) }
}

is(WarnProbe::state(), '110', 'file-level use warnings');
{
    no warnings 'void';
    is(WarnProbe::state(), '010', 'no warnings for one category');
}
{
    no warnings;
    is(WarnProbe::state(), '000', 'no warnings for all categories');
}
{
    no warnings 'uninitialized';
    is(WarnProbe::state(), '100', 'other category disabled');
}
{
    use warnings FATAL => 'void';
    is(WarnProbe::state(), '111', 'fatal category');
}
is(WarnProbe::state(), '110', 'file-level warnings after the blocks');

{
    my @seen;
    for my $i (1 .. 2) {
        my $s = WarnProbe::state();
        { no warnings 'void'; $s .= ':' . WarnProbe::state() }
        $s .= ':' . WarnProbe::state();
        push @seen, $s;
    }
    is_deeply(\@seen, ['110:010:110', '110:010:110'], 'nested blocks in a loop');
}

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };
    {
        no warnings 'void';
        WarnProbe::maybe_warn('should not warn');
    }
    WarnProbe::maybe_warn('should warn');
    is(scalar(@warnings), 1, 'warnif honours a block-level no warnings');
    like($warnings[0] // '', qr/should warn/, 'warnif warns where enabled');
}

done_testing();
