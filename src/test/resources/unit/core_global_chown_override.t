use strict;
use warnings;
use Test::More;

our $CHOWN_CALLS = 0;
BEGIN {
    *CORE::GLOBAL::chown = sub { $CHOWN_CALLS++; return 0 };
}

my $path = 'not-a-real-file';
my $result = chown(-1, -1, $path);
is($result, 0, 'chown returns the override result');
is($CHOWN_CALLS, 1, 'CORE::GLOBAL chown override is invoked');

done_testing();
