use strict;
use warnings;
use Test::More tests => 1;

my %source = (left => 1, right => 2);
my %empty;
my %reversed = reverse %source, %empty;
is_deeply(\%reversed, { 1 => 'left', 2 => 'right' },
    'reverse flattens multiple hash arguments before reversing');
