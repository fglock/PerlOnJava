use strict;
use warnings;
use Test::More;
use Math::BigRat;

sub report_context { wantarray ? 'list' : 'scalar' }

my @scalarized = map { '' . report_context() } (1);
my @direct = map { report_context() } (1);
my @rat = map { Math::BigRat->new($_) } ('41317.5');

is($scalarized[0], 'scalar', 'nested scalar call keeps scalar context in map');
is($direct[0], 'list', 'map block result keeps list context');
is("$rat[0]", '82635/2', 'Math::BigRat parses map value as a decimal');

done_testing();
