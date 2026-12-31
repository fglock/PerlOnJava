use strict;
use warnings;
use Test::More;

ok(1, 'parent assertion before subtest');
subtest 'nested fork before any subtest assertion' => sub {
    my $pid = fork();
    die "Can't fork: $!" unless defined $pid;
    exit 0 unless $pid;
    waitpid $pid, 0;
    ok(1, 'nested assertion after child exits');
};
ok(1, 'parent continues after subtest');
done_testing;
