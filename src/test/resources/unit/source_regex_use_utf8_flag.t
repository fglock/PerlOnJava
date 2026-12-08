use strict;
use warnings;
use utf8;
use Test::More tests => 1;

my $value = '1år senare';
$value =~ s/år/å/;
is($value, '1å senare', 'use utf8 source regex keeps character semantics');
