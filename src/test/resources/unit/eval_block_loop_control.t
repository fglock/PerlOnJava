use strict;
use warnings;
use Test::More;

# Unlabeled next inside eval { ... } inside for loop
{
    my @got;
    for (1 .. 4) {
        eval { next if $_ == 1 || $_ == 3 };
        push @got, $_;
    }
    is_deeply(\@got, [2, 4], 'unlabeled next inside eval { ... } skips to next for-loop iteration');
}

# Unlabeled last inside eval { ... } inside while loop
{
    my @got;
    my $i = 0;
    while ($i < 5) {
        $i++;
        eval { last if $i == 3 };
        push @got, $i;
    }
    is_deeply(\@got, [1, 2], 'unlabeled last inside eval { ... } exits enclosing while loop');
}

# Unlabeled redo inside eval { ... } inside for loop
{
    my @got;
    my $retried = 0;
    for my $x (1, 2) {
        push @got, $x;
        eval {
            if ($x == 1 && !$retried) {
                $retried = 1;
                redo;
            }
        };
    }
    is_deeply(\@got, [1, 1, 2], 'unlabeled redo inside eval { ... } restarts enclosing for loop');
}

# Unlabeled next/last inside eval { ... } inside bare block
{
    my $after_eval = 0;
    {
        eval { next; };
        $after_eval = 1;
    }
    is($after_eval, 0, 'unlabeled next inside eval { ... } exits enclosing bare block');
}

# Labeled next inside eval { ... }
{
    my @got;
    OUTER: for my $i (1 .. 3) {
        eval { next OUTER if $i == 2 };
        push @got, $i;
    }
    is_deeply(\@got, [1, 3], 'labeled next OUTER inside eval { ... } targets OUTER');
}

done_testing();
