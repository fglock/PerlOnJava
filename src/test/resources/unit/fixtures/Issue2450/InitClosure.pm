package Issue2450::InitClosure;
use strict;
use warnings;

my $after = 1;
*after = sub () { $after };
INIT { $after = 2 }

my $before = 3;
INIT { $before = 4 }
*before = sub () { $before };

my $shadowed = 5;
*shadowed = sub () { $shadowed };
INIT { my $shadowed = 6; ++$shadowed }

1;
