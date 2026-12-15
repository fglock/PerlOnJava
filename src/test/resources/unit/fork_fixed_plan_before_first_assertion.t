use strict;
use warnings;
use Test::More;

plan tests => 3;

my $pid = fork();
SKIP: {
    skip "fork unavailable: $!", 3 unless defined $pid;
    exit 0 unless $pid;

    pass 'fixed plan remains active before the first assertion';
    pass 'second planned assertion';
    pass 'third planned assertion';
    waitpid($pid, 0);
}
