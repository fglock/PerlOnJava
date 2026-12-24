use strict;
use warnings;
use Test::More;
use Time::Piece;

my $invalid_month = eval {
    Time::Piece->strptime('2026-13-01T00:00:00', '%Y-%m-%dT%H:%M:%S');
    1;
};
ok(!$invalid_month, 'strptime rejects an out-of-range numeric month');

my $date = Time::Piece->strptime(
    'Sun, 05 Jul 2026 13:37:42 GMT',
    '%a, %d %b %Y %H:%M:%S GMT',
);
is(
    $date->strftime('%Y-%m-%d %H:%M:%S'),
    '2026-07-05 13:37:42',
    'strptime accepts adjacent literal letters',
);

done_testing();
