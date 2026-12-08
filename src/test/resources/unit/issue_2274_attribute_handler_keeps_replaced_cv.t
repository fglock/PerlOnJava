use strict;
use warnings;
use Test::More tests => 2;
use Attribute::Handlers;
no warnings 'redefine';

our @saved;

sub UNIVERSAL::keep : ATTR(CODE) {
    push @saved, $_[2];
}

sub handler : keep { 'base' }
sub handler : keep { 'recursive' }

is(scalar @saved, 2, 'both declarations reach their attribute handler');
is($saved[0]->(), 'base', 'the first handler receives its original code reference');
