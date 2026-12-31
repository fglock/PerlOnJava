package PhaseInitFixture::Deferred;
use strict;
use warnings;

our @events;
my $initialized = 0;
push @events, "load:${^GLOBAL_PHASE}";

eval q{
    no warnings;
    $initialized = $initialized;
    sub INIT { push @events, "init:${^GLOBAL_PHASE}:" . ++$initialized }
    1;
} or die $@;

1;
