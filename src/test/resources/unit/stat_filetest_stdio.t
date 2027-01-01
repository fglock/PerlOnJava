use strict;
use warnings;
use Test::More;

# File test operators on STDERR (globref and glob)
ok(-e \*STDERR, '-e \*STDERR is true');
is(0 + $!, 0, '$! cleared after -e \*STDERR');
ok(-e *STDERR, '-e *STDERR is true');
ok(-w \*STDERR, '-w \*STDERR is true');

# File test operators on STDOUT and STDIN
ok(-e \*STDOUT, '-e \*STDOUT is true');
ok(-w \*STDOUT, '-w \*STDOUT is true');
ok(-e \*STDIN, '-e \*STDIN is true');
ok(-r \*STDIN, '-r \*STDIN is true');

# Non-directory / defined checks on STDERR
ok(!-d \*STDERR, '-d \*STDERR is false');
ok(defined(-f \*STDERR), '-f \*STDERR is defined');
ok(defined(-s \*STDERR), '-s \*STDERR is defined');
ok(defined(-z \*STDERR), '-z \*STDERR is defined');

# stat() on STDIN, STDOUT, STDERR
my @st_err = stat(\*STDERR);
is(scalar(@st_err), 13, 'stat(\*STDERR) returns 13 elements');
ok(scalar(stat(\*STDERR)), 'scalar stat(\*STDERR) is true');
my @st_err_glob = stat(*STDERR);
is(scalar(@st_err_glob), 13, 'stat(*STDERR) returns 13 elements');
my @st_out = stat(\*STDOUT);
is(scalar(@st_out), 13, 'stat(\*STDOUT) returns 13 elements');
my @st_in = stat(\*STDIN);
is(scalar(@st_in), 13, 'stat(\*STDIN) returns 13 elements');

# _ stat cache follow-ups after filetest and stat on StandardIO
ok(-e \*STDERR, '-e \*STDERR populates _ cache');
ok(-e _, '-e _ is true after -e \*STDERR');
ok(-w _, '-w _ is true after -e \*STDERR');
my @st_cached = stat(_);
is(scalar(@st_cached), 13, 'stat(_) returns 13 elements after -e \*STDERR');

ok(scalar(stat(\*STDOUT)), 'stat(\*STDOUT) populates _ cache');
ok(-e _, '-e _ is true after stat(\*STDOUT)');
ok(-w _, '-w _ is true after stat(\*STDOUT)');

# Duplicated StandardIO handle
open my $dup_err, '>&', \*STDERR or die "dup STDERR: $!";
ok(-e $dup_err, '-e on dup of \*STDERR is true');
my @st_dup = stat($dup_err);
is(scalar(@st_dup), 13, 'stat on dup of \*STDERR returns 13 elements');
close $dup_err;

done_testing();
