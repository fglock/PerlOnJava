use strict;
use warnings;
use Test::More tests => 2;

my $path = $INC{'strict.pm'};
my $exists_and_readable = -e $path && -r _ && -s _;
my @stat = stat _;

ok($exists_and_readable, 'JAR resource passes existence, readability, and size tests');
is(scalar @stat, 13, 'stat on the cached JAR resource returns all fields');
