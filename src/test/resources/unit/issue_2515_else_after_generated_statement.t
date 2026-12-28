use strict;
use warnings;
use Test::More;

my $error;
{
    local $@;
    eval q{
        if (1) {
            1;
        }
        my $generated = 1;
        else {
            2;
        }
    };
    $error = $@;
}

like($error, qr/syntax error/, 'else after an intervening statement is rejected');

done_testing();
