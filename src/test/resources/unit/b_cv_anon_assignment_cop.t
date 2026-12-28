use strict;
use warnings;
use B qw(main_root OPf_KIDS);
use Test::More;

my $assignment_start = __LINE__ + 1;
my $closure = sub {
    return 'sample';
}
;
my $assignment_end = __LINE__ - 1;

sub cop_lines {
    my ($op) = @_;
    my @lines;
    push @lines, $op->line if $op->isa('B::COP');
    if ($op->flags & OPf_KIDS) {
        for (my $child = $op->first; $$child; $child = $child->sibling) {
            push @lines, cop_lines($child);
        }
    }
    return @lines;
}
my @lines = cop_lines(main_root());
ok(grep($_ == $assignment_end, @lines), 'outer COP resumes on the anonymous assignment terminator');
ok(!grep($_ == $assignment_start, @lines), 'outer COP skips the line where anonymous compilation starts');
is($closure->(), 'sample', 'the closure remains callable');
done_testing;
