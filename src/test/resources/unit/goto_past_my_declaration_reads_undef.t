use strict;
use warnings;
no warnings 'uninitialized';
use Test::More;

# A forward goto past a "my" declaration leaves that lexical with fresh
# undef storage.  The value of an expression computed before the jump (for
# example the goto's own condition) must never become the lexical's value.

{
    my @seen;
    my $n = 0;
  AGAIN:
    $n++;
    if ($n == 1) { goto SKIP; }
    my $late = 'set';
  SKIP:
    {
        push @seen, defined($late) ? $late : 'undef';
    }
    $late = 'written';
    push @seen, $late;
    goto AGAIN if $n < 2;
    is(join(',', @seen), 'undef,written,set,written',
        'goto over my $x = ... reads undef, then the declaration runs on the second pass');
}

{
    my $k = 3;
    goto PAST_SCALAR if $k + 1 == 4;
    my $x = 'x';
  PAST_SCALAR:
    ok(!defined $x, 'skipped my $x does not inherit an arithmetic temporary');
    $x = undef;
    ok(!defined $x, 'assigning undef to the skipped scalar works');
    my $ref = \$x;
    $$ref = 'via-ref';
    is($x, 'via-ref', 'a reference to the skipped scalar aliases its storage');
}

{
    my $k = 3;
    goto PAST_LIST if "a$k" eq 'a3';
    my ($p, $q) = (1, 2);
  PAST_LIST:
    ok(!defined $p && !defined $q, 'goto over my ($p, $q) = ... leaves both undef');
}

{
    my @seen;
    for my $i (1 .. 3) {
        goto IN_LOOP if $i != 2;
        my $y = "y$i";
      IN_LOOP:
        push @seen, defined $y ? $y : 'undef';
    }
    is(join(',', @seen), 'undef,y2,undef',
        'goto over a declaration inside a loop body reads undef on each skipped iteration');
}

{
    my @list = (5, 6);
    goto PAST_AGGREGATES if @list == 2;
    my @arr = (1, 2);
    my %h = (a => 1);
  PAST_AGGREGATES:
    is(scalar(@arr), 0, 'skipped my @arr is empty');
    is(scalar(keys %h), 0, 'skipped my %h is empty');
    push @arr, 'z';
    $h{k} = 'v';
    is("@arr", 'z', 'skipped array is writable');
    is($h{k}, 'v', 'skipped hash is writable');
}

{
    my $x = 'outer';
    {
        goto SHADOW if 1;
        my $x = 'inner';
      SHADOW:
        ok(!defined $x, 'a skipped shadowing declaration reads undef');
    }
    is($x, 'outer', 'the shadowed outer lexical keeps its value');
}

{
    my $x = 'kept';
    {
        my $x = 'inner';
        goto NOT_SKIPPED if length $x;
    }
  NOT_SKIPPED:
    is($x, 'kept', 'a lexical declared before the goto source is not reset');
}

{
    my $count = 0;
    my $x = 'start';
  BACK:
    $count++;
    my $before = $x;
    $x = "pass$count";
    goto BACK if $count < 2;
    is($before, 'pass1', 'a backward goto does not reset lexicals declared before the label');
}

done_testing();
