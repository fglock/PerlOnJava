use strict;
use warnings;
use Test::More;

# Reads of scalar lexicals must see a live, writable cell whether or not the
# declaring statement ran on the path that reached them.

# A plain declaration statement reaches every later read in its block.
{
    my $total = 0;
    for my $i (1 .. 5) {
        my $square = $i * $i;
        my ($half, $rest) = (int($square / 2), $square % 2);
        $total += $half * 2 + $rest;
    }
    is($total, 55, 'loop-body declarations give a fresh cell each iteration');
}

# Each iteration's declaration creates a distinct cell, even when captured.
{
    my @subs;
    for my $i (1 .. 3) {
        my $value = $i * 10;
        push @subs, sub { $value };
    }
    is(join(',', map { $_->() } @subs), '10,20,30', 'captured loop lexicals stay distinct');
}

# References taken after the declaration alias the same cell.
{
    my $cell = 1;
    my $ref = \$cell;
    $$ref = 7;
    is($cell, 7, 'reference to a declared lexical aliases its cell');
}

# A named sub can read a file-level lexical before its declaration runs.
our @early;
my $file_lexical = 'assigned';
sub read_file_lexical {
    no warnings 'uninitialized';
    push @early, defined $file_lexical ? $file_lexical : 'undef';
    $file_lexical .= '' if defined $file_lexical;
}
BEGIN { read_file_lexical() }
read_file_lexical();
is(join(',', @early), 'undef,assigned', 'named sub sees file lexical before and after its declaration ran');

# A declaration inside a short-circuited expression does not run.
{
    my $flag = 0;
    $flag and my $maybe = 5;
    ok(!defined $maybe, 'short-circuited declaration leaves the lexical undefined');
    $maybe = 6;
    is($maybe, 6, 'short-circuited declaration still yields a writable cell');
}

# Declarations in nested blocks and string eval.
{
    my $outer = 3;
    my $sum = 0;
    {
        my $inner = $outer + 1;
        $sum = $inner * 2;
    }
    is($sum, 8, 'nested block declaration reads outer lexical');
    is(eval '$outer + 2', 5, 'string eval reads the declared lexical');
}

# Recursion gives each frame its own cell.
sub depth { my $n = shift; my $here = $n; return $n ? depth($n - 1) + $here : 0 }
is(depth(4), 10, 'recursive frames keep separate cells');

done_testing();
