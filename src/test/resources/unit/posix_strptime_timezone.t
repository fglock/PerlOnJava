use strict;
use warnings;
use Test::More;
plan skip_all => 'requires libc strptime on Linux or macOS'
    unless $^O eq 'linux' || $^O eq 'darwin';
plan skip_all => 'POSIX::strptime is not installed'
    unless eval { require POSIX::strptime; 1 };

my $code = q{use POSIX::strptime (); my @r = POSIX::strptime($ARGV[0], $ARGV[1]); print join(q(,), @r[0..5]), qq(\n);};

my @cases = (
    ['2024-02-29 13:14:15 +0000', '%F %T %z', '15,14,13,29,1,124'],
    ['2024-02-29 13:14:15 +0530', '%F %T %z', '15,14,13,29,1,124'],
    ['2024-02-29 13:14:15 -0800', '%F %T %z', '15,14,13,29,1,124'],
    ['2024-07-01 23:59:58 -0800', '%F %T %z', '58,59,23,1,6,124'],
    ['13:14:15 +0530 2024-02-29', '%T %z %F', '15,14,13,29,1,124'],
);

for my $tz ('Asia/Kolkata', 'America/New_York', 'Europe/Berlin', 'UTC') {
    for my $case (@cases) {
        my ($in, $fmt, $want) = @$case;
        local $ENV{TZ} = $tz;
        my $got = qx{"$^X" -e '$code' '$in' '$fmt'};
        chomp $got;
        is($got, $want, "TZ=$tz '$in' with '$fmt' leaves fields unchanged");
    }
}

done_testing();
