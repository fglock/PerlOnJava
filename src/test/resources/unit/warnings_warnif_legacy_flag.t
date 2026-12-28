use strict;
use Test::More;
{
    package WarningFixture;
    sub old { warnings::warnif('deprecated', 'old warning') }
}
my @warnings;
{
    local $^W = 1;
    local $SIG{__WARN__} = sub { push @warnings, shift };
    {
        no warnings 'deprecated';
        WarningFixture::old();
    }
    is(scalar @warnings, 0, 'lexical no warnings overrides the legacy flag');
    {
        use warnings 'deprecated';
        WarningFixture::old();
    }
    is(scalar @warnings, 1, 'same category warns in an enabled scope');
}
done_testing();
