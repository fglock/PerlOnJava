use strict;
use warnings;
use B qw(main_root OPf_KIDS);
use Test::More tests => 2;

my @runtime_lines;
my $start = __LINE__;
sub collect_cop_lines {
    my ($op, $lines) = @_;
    if ($op->isa('B::COP') && $op->file eq __FILE__) {
        push @$lines, $op->line;
    }
    if ($op->flags & OPf_KIDS) {
        for (my $child = $op->first; $$child; $child = $child->sibling) {
            collect_cop_lines($child, $lines);
        }
    }
}
collect_cop_lines(main_root(), \@runtime_lines);
is($runtime_lines[0], $start - 1, 'main optree starts after its compile-time imports');
ok(!grep($_ <= 4, @runtime_lines), 'compile-time imports have no runtime COP');
