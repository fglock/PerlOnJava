use strict;
use warnings;
use Test::More;

my @warnings;
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    eval q{
        use warnings;
        42;
        1;
    };
    die $@ if $@;
}

is(scalar @warnings, 1, 'void-context constant emits one warning');
like($warnings[0], qr/Useless use of a constant \(42\) in void context/,
    'warning identifies the useless constant');
like($warnings[0], qr/at \(eval \d+\) line 3\./,
    'warning identifies the eval source line of the constant');

done_testing();
