use strict;
use warnings;
use Test::More;

# Perl 5 TIME_UPPER_BOUND is 67767976233316800 (2147483647-12-29 12:00:00 UTC).
# Values above this bound must fail and emit overflow warnings even though
# tm_year (2147481747) still fits in a signed 32-bit int.
my $biggest  = 67767976233316800.0;
my $big_time = $biggest + 200;

SKIP: {
    skip 'Cannot represent TIME_UPPER_BOUND + 200 in NV', 6
        if $big_time - 200 != $biggest || $big_time == $biggest;

    my $big_time_f = sprintf('%.0f', $big_time);

    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };

    my $res = gmtime($big_time);
    is($res, undef, 'gmtime(TIME_UPPER_BOUND + 200) returns undef in scalar context');
    is(scalar(@warnings), 2, 'gmtime(TIME_UPPER_BOUND + 200) emits two overflow warnings');
    like($warnings[0], qr/^gmtime\(\Q$big_time_f\E\) too large/, 'first warning reports too large');
    like($warnings[1], qr/^gmtime\(\Q$big_time_f\E\) failed/, 'second warning reports failed');

    @warnings = ();
    my @list_res = do {
        no warnings 'overflow';
        gmtime($big_time);
    };
    is_deeply(\@list_res, [], 'gmtime(TIME_UPPER_BOUND + 200) returns empty list under no warnings overflow');
    is_deeply(\@warnings, [], 'no warnings overflow suppresses TIME_UPPER_BOUND + 200 warnings');
}

done_testing();
