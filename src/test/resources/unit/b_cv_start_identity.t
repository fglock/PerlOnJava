use strict;
use warnings;
use Test::More;
use B qw(svref_2object);

my $first_line = __LINE__ + 1;
sub first_start_identity { int(4.5) }
sub other_start_identity { int(3.2) }

my $first = svref_2object(\&first_start_identity)->START;
my $observed_again = svref_2object(\&first_start_identity)->START;
my $other = svref_2object(\&other_start_identity)->START;
isa_ok($first, 'B::COP');
is($$first, $$observed_again, 'the same CV exports the same START identity');
isnt($$first, $$other, 'independent CVs have independent START identities');
is($first->line, $first_line, 'START identity does not alter source location');
done_testing;
