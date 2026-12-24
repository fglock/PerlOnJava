use strict;
use warnings;
use Test::More;

our $syswrite_calls = 0;
BEGIN {
    *CORE::GLOBAL::syswrite = sub {
        $main::syswrite_calls++;
        return length($_[1]);
    };
}

my $result = syswrite \*STDOUT, 'native', 6;
is($result, 6, 'syswrite override returns its result');
is($syswrite_calls, 1, 'syswrite override receives the call');
done_testing();
