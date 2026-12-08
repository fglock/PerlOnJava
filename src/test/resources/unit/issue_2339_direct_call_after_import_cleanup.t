use strict;
use warnings;
use Test::More tests => 3;
use lib 'src/test/resources/unit/lib';
use Issue2339::Clean::Up;

is(Issue2339::Clean::Up::okay(), 1, 'unrelated subroutine remains available');
is(Issue2339::Clean::Up::not(), 0,
    'compiled direct call retains the imported CV after cleanup');
my $missing = eval { Issue2339::Clean::Up::not_okay() };
like($@, qr/Undefined subroutine &Issue2339::Clean::Up::not_okay/,
    'cleanup removes the imported package entry');
