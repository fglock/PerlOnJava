use strict;
use warnings;
use Test::More;

# caller() at the bottom of a deep call chain must report every frame,
# whether the requested level is near the top of the stack or far below it.

my $depth = 90;
my @frames;
my @scalar_callers;
our $recursive_line;

package Outer;
sub enter { main::recurse($_[0]) }

package main;

sub recurse {
    my ($n) = @_;
    if ($n > 0) {
        $recursive_line = __LINE__; return recurse($n - 1);
    }
    for my $level (0 .. $depth + 3) {
        my @c = caller($level);
        push @frames, @c ? [ @c[0 .. 3] ] : undef;
    }
    push @scalar_callers, scalar caller();
    push @scalar_callers, Inner::who();
    return scalar @frames;
}

package Inner;
sub who { return scalar caller() }

package main;

my $count = Outer::enter($depth);
is $count, $depth + 4, 'collected one result per requested level';

for my $level (0 .. $depth - 1) {
    my $f = $frames[$level];
    ok defined $f, "level $level exists" or next;
    is $f->[3], 'main::recurse', "level $level reports the recursive sub";
    is $f->[2], $recursive_line, "level $level reports the recursive call line";
    is $f->[0], 'main', "level $level reports the caller package";
}

is $frames[$depth][3], 'main::recurse', 'outermost recurse frame';
is $frames[$depth][0], 'Outer', 'outermost recurse frame was called from Outer';
is $frames[$depth + 1][3], 'Outer::enter', 'Outer::enter frame';
ok !defined $frames[$depth + 2], 'no frame above the top-level call';
ok !defined $frames[$depth + 3], 'no frame two levels above the top-level call';

is $scalar_callers[0], 'main', 'scalar caller() in the deepest frame';
is $scalar_callers[1], 'main', 'scalar caller() in a sub called from main';

done_testing;
