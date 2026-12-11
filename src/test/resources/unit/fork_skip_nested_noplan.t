use strict;
use warnings;
use Test::More;

ok(1, 'parent assertion before subtest');
subtest 'nested fork after parent assertions' => sub {
    ok(1, 'nested assertion before fork');
    ok(1, 'another nested assertion before fork');
    my $pid = fork();
    die "Can't fork: $!" unless defined $pid;
    exit 0 unless $pid;
    waitpid $pid, 0;
    ok(1, 'nested assertion after child exits');
};
ok(1, 'parent continues after subtest');
done_testing;
