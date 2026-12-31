use strict;
use warnings;
use Test::More;
use Fcntl qw(F_GETFL F_SETFD FD_CLOEXEC);
use File::Temp qw(tempfile);

my ($fh, $filename) = tempfile(UNLINK => 1);
close $fh;

open my $rfh, '<', $filename or die "open $filename: $!";

my $flags = fcntl($rfh, F_GETFL, 0);
ok($flags, 'fcntl(F_GETFL) returns a true value');
if (0 + $flags == 0) {
    is("$flags", '0 but true', 'fcntl(F_GETFL) stringifies to "0 but true" when zero');
    cmp_ok($flags, '==', 0, 'fcntl(F_GETFL) is numerically 0');
} else {
    pass('fcntl(F_GETFL) returned non-zero flags');
    pass('numeric comparison skipped for non-zero flags');
}

my $setfd = fcntl($rfh, F_SETFD, FD_CLOEXEC);
ok($setfd, 'fcntl(F_SETFD, FD_CLOEXEC) returns a true value');
is("$setfd", '0 but true', 'fcntl(F_SETFD) stringifies to "0 but true"');
cmp_ok($setfd, '==', 0, 'fcntl(F_SETFD) is numerically 0');

close $rfh;

$! = 0;
my $closed_res = fcntl($rfh, F_GETFL, 0);
ok(!defined $closed_res, 'fcntl() on closed filehandle returns undef');
ok($! != 0, 'fcntl() on closed filehandle sets $!');

done_testing();
