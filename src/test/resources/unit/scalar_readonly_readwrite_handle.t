use strict;
use warnings;
use Test::More tests => 2;

my $fh;
open $fh, '+<', \"read-only literal" or die "open read-only scalar handle: $!";
is(scalar <$fh>, 'read-only literal', 'read-write scalar handle can read a literal reference');
ok(close($fh), 'read-write scalar handle closes');
