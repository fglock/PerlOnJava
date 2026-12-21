use strict;
use warnings;
use Test::More;
use B ();

my $first_statement_line = __LINE__ + 2;
my $callback = sub {
    my $value = 1;
    $value++;
};
my $last_statement_line = __LINE__ - 2;

my @lines;
my $op = B::svref_2object($callback)->START;
while (ref($op) ne 'B::NULL') {
    push @lines, $op->line if $op->can('line');
    $op = $op->next;
}

is($lines[0], $first_statement_line, 'B optree starts at the first statement');
is($lines[-1], $last_statement_line, 'B optree includes the final statement line');

done_testing;
