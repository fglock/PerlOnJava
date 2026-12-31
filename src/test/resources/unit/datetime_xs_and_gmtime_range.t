use strict;
use warnings;
use Config;
use Test::More;

# 1. gmtime overflow warnings respect `no warnings 'overflow'`
for my $epoch ( 1e30, -1e30, 1e300, -1e300 ) {
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };

    my @res = do {
        no warnings 'overflow';
        gmtime($epoch);
    };
    is_deeply( \@res, [], "gmtime($epoch) returns empty list" );
    is_deeply( \@warnings, [], "gmtime($epoch) does not warn under no warnings 'overflow'" );
}

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    my @res = gmtime(1e30);
    is_deeply( \@res, [], 'gmtime(1e30) returns empty list with warnings enabled' );
    ok( scalar(@warnings) >= 1, 'gmtime(1e30) warns when overflow warnings are enabled' );
    like( $warnings[0], qr/too large/, 'gmtime(1e30) warning mentions too large' );
}

# 2. gmtime 64-bit epoch range (beyond java.time.Instant bounds)
SKIP: {
    skip 'These tests require 64-bit integers', 2 unless $Config{ivsize} >= 8;

    is_deeply(
        [ gmtime(-67_768_040_609_740_800) ],
        [ 0, 0, 0, 1, 0, -2147483648, 4, 0, 0 ],
        'gmtime handles smallest 32-bit tm_year epoch'
    );
    is_deeply(
        [ gmtime(67_767_976_233_316_800) ],
        [ 0, 0, 12, 29, 11, 2147481747, 0, 362, 0 ],
        'gmtime handles largest 64-bit test epoch'
    );
}

# 3. DateTime XS 64-bit date range and O(1) seconds normalization
SKIP: {
    my $has_dt = ( $Config{archname} =~ /^java-/i
            && eval { require XSLoader; XSLoader::load('DateTime'); defined(&DateTime::_rd2ymd) } )
        || eval { require DateTime; DateTime->VERSION('1.69'); 1 };
    skip 'DateTime >= 1.69 (or PerlOnJava DateTime XS) not available', 12 unless $has_dt;
    skip 'These tests require 64-bit integers', 12 unless $Config{ivsize} >= 8;

    my $max_int  = ~0 >> 1;
    my $min_int  = -$max_int - 1;
    my $max_year = do { use integer; $max_int / 400 };

    is_deeply(
        [ DateTime->_rd2ymd( $max_int, 1 ) ],
        [ 25_252_734_927_766_555, 7, 27, 7, 208, 3, 27 ],
        '_rd2ymd handles largest 64-bit RD day'
    );
    is_deeply(
        [ DateTime->_rd2ymd( $min_int, 1 ) ],
        [ -25_252_734_927_766_554, 6, 6, 6, 157, 2, 67 ],
        '_rd2ymd handles smallest 64-bit RD day'
    );

    for my $ymd ( [ $max_year, 12, 31 ], [ -$max_year, 1, 1 ] ) {
        my $rd = DateTime->_ymd2rd(@$ymd);
        is_deeply(
            [ DateTime->_rd2ymd($rd) ],
            $ymd,
            "@$ymd round-trips through _ymd2rd and _rd2ymd"
        );
    }

    is(
        DateTime->_ymd2rd( "$max_year", '1', '1' ),
        DateTime->_ymd2rd( $max_year,   1,   1 ),
        '_ymd2rd parses large digit strings without double precision loss'
    );

    {
        package DT::Counter;
        sub TIESCALAR { my $v = $_[1]; bless \$v, $_[0] }
        sub FETCH { return ${ $_[0] }++ }
    }
    tie my $tied_year, 'DT::Counter', 2020;
    is_deeply(
        [ map { DateTime->_ymd2rd( $tied_year, 1, 1 ) } 1 .. 3 ],
        [ map { DateTime->_ymd2rd( $_,         1, 1 ) } 2020 .. 2022 ],
        '_ymd2rd reads tied year once per call'
    );

    for my $bad (
        [ $max_year + 1, 1, 1 ],
        [ 1e30, 1, 1 ],
        [ 2020, $max_int, 1 ],
        [ 2020, 1, $max_int ],
    ) {
        eval { DateTime->_ymd2rd(@$bad) };
        like( $@, qr/is out of the range that DateTime supports/, "_ymd2rd croaks for @$bad" );
    }

    SKIP: {
        my $has_dt_170 = ( $Config{archname} =~ /^java-/i
                && eval { require XSLoader; XSLoader::load('DateTime'); defined(&DateTime::_rd2ymd) } )
            || eval { require DateTime; DateTime->VERSION('1.70'); 1 };
        skip 'DateTime >= 1.70 (or PerlOnJava DateTime XS) not available', 5 unless $has_dt_170;

        my $max_month = do { use integer; $max_int / 16 };
        my $max_day   = do { use integer; $max_int / 32 };
        my %range     = (
            Year  => quotemeta("(-$max_year to $max_year)"),
            Month => quotemeta("(-$max_month to $max_month)"),
            Day   => quotemeta("(-$max_day to $max_day)"),
        );
        for my $case (
            [ Year  => $max_year + 1, 1, 1 ],
            [ Year  => $max_year, 27, 1 ],
            [ Year  => 1e30, 1, 1 ],
            [ Month => 2020, $max_int, 1 ],
            [ Day   => 2020, 1, $max_int ],
        ) {
            my ( $what, @ymd ) = @$case;
            eval { DateTime->_ymd2rd(@ymd) };
            like(
                $@,
                qr/\A$what \S+ is out of the range that DateTime supports $range{$what} at /,
                "_ymd2rd range message includes bounds for $what (@ymd)"
            );
        }
    }

    my $near_min = -9_223_372_036_854_775_807 + 9;
    {
        my ( $d, $s ) = ( 737425, $near_min );
        DateTime->_normalize_tai_seconds( $d, $s );
        is_deeply(
            [ $d, $s ],
            [ -106_751_990_429_876, 30602 ],
            '_normalize_tai_seconds handles seconds near 64-bit min'
        );
    }
    {
        my ( $d, $s ) = ( 737425, $near_min );
        DateTime->_normalize_leap_seconds( $d, $s );
        is_deeply(
            [ $d, $s ],
            [ -106_751_990_429_876, 30629 ],
            '_normalize_leap_seconds handles seconds near 64-bit min in O(1)'
        );
    }
}

done_testing();
