use strict;
use warnings;
use B qw(OPf_KIDS svref_2object);
use Test::More;

sub leaf_yes { 'yes' }
sub leaf_no { 'no' }

sub in_expression {
    my $value = shift;
    ($value ? leaf_yes() : leaf_no()) . '!';
}

sub short_and { my $value = shift; ($value && leaf_yes()) . '!' }
sub short_or { my $value = shift; ($value || leaf_yes()) . '!' }
sub short_dor { my $value = shift; ($value // leaf_yes()) . '!' }

sub preorder {
    my ($op) = @_;
    return () if $op->isa('B::NULL');
    my @found = ($op);
    if ($op->flags & OPf_KIDS) {
        for (my $child = $op->first; $$child; $child = $child->sibling) {
            push @found, preorder($child);
        }
    }
    return @found;
}

sub find_call {
    my ($op) = @_;
    my %visited;
    while ($$op && !$visited{$$op}++) {
        return $op if $op->name eq 'entersub';
        $op = $op->next;
    }
    return;
}

my @ops = preorder(svref_2object(\&in_expression)->ROOT);
my ($condition) = grep { $_->name eq 'cond_expr' } @ops;
isa_ok($condition, 'B::LOGOP');
my $true_call = $condition && $condition->can('other') && find_call($condition->other);
my $false_call = $condition && find_call($condition->next);
ok($true_call && $false_call, 'both branches reach a call');
ok($true_call && $false_call && $$true_call != $$false_call, 'branches have distinct call operations');
my $true_resume = $true_call && $true_call->next;
my $false_resume = $false_call && $false_call->next;
ok($true_resume && $false_resume && $$true_resume && $$true_resume == $$false_resume,
    'both branch calls join at the same continuation');
my %tree = map { $$_ => $_ } @ops;
ok($true_resume && $tree{$$true_resume}, 'continuation belongs to this CV');

for my $case ([and => \&short_and], [or => \&short_or], [dor => \&short_dor]) {
    my ($name, $code) = @$case;
    my ($branch) = grep { $_->name eq $name } preorder(svref_2object($code)->ROOT);
    isa_ok($branch, 'B::LOGOP');
    my $rhs = $branch && $branch->can('other') && find_call($branch->other);
    ok($rhs, "$name can enter its right operand");
    ok($rhs && ${ $branch->next } && ${ $branch->next } == ${ $rhs->next },
        "$name resumes at the same operation if the right operand is skipped");
}

done_testing;
