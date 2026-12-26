use strict;
use warnings;
use Test::More tests => 2;
use Scalar::Util qw(dualvar);

my %constant = (
    RDWR  => dualvar(2, 'RDWR'),
    CREAT => dualvar(64, 'CREAT'),
);
my $flags = $constant{RDWR} | $constant{CREAT};
is($flags + 0, 66, 'numeric OR uses dualvar numeric values');

my @names = grep { ($flags & $constant{$_}) == $constant{$_} } qw(CREAT RDWR);
is(join('|', @names), 'CREAT|RDWR', 'bitfield reverse mapping recognizes both dualvar flags');
