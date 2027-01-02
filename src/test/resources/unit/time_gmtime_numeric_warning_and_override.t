use strict;
use warnings;
use Test::More tests => 6;

my $mock_time = 1357714248;
BEGIN {
    *CORE::GLOBAL::time = sub () { return $mock_time };
}

is(time(), 1357714248, 'CORE::GLOBAL::time override works in main');
{
    package OtherPkg;
    ::is(time(), 1357714248, 'CORE::GLOBAL::time override works in another package');
}

{
    my @w;
    local $SIG{__WARN__} = sub { push @w, @_ };
    my @t = gmtime("stinky");
    is(scalar(@t), 9, 'gmtime("stinky") returns 9 elements');
    like($w[0] // '', qr/Argument "stinky" isn't numeric in gmtime/,
        'gmtime("stinky") warning includes "in gmtime"');
}

{
    my @w;
    local $SIG{__WARN__} = sub { push @w, @_ };
    my @t = localtime("stinky");
    is(scalar(@t), 9, 'localtime("stinky") returns 9 elements');
    like($w[0] // '', qr/Argument "stinky" isn't numeric in localtime/,
        'localtime("stinky") warning includes "in localtime"');
}
