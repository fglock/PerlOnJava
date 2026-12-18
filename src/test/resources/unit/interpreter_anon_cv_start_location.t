use strict;
use warnings;
use Test::More tests => 4;
use B;

my $anonymous_line = __LINE__ + 1;
my $anonymous = sub { 1 };
my $anonymous_cv = B::svref_2object($anonymous);
my $start = $anonymous_cv->START;
isa_ok($start, 'B::COP', 'anonymous interpreted CV has a start op');
is($anonymous_cv->FILE, __FILE__, 'anonymous interpreted CV retains its source file');
is($start->line, $anonymous_line, 'anonymous interpreted CV retains its declaration line');

sub forward_declaration;
is(ref(B::svref_2object(\&forward_declaration)->START), 'B::NULL',
    'forward declaration has no start op');
