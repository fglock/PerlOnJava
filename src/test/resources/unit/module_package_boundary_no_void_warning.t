use strict;
use warnings;
use Test::More;

my @warnings;
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    eval q{
        package Boundary::First;
        use warnings;
        1;
        package Boundary::Second;
        1;
    };
    is($@, '', 'package declarations compile');
}

is_deeply(\@warnings, [], 'module true value before a package boundary is not void');

done_testing();
