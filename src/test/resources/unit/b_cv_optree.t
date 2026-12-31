use strict;
use warnings;
use B qw(OPf_KIDS main_cv main_root main_start ppname svref_2object);
use Test::More;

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

my $counter = 7;
my @history = (9);
my %weights = (base => 5);
my $closure = sub { $counter + scalar(@history) + scalar(keys %weights) };
my $cv = svref_2object($closure);
my $root = $cv->ROOT;
my ($names) = $cv->PADLIST->ARRAY;
my %pad_accesses = map { $names->ARRAYelt($_->targ)->PV => $_->name }
    grep { $_->name =~ /\Apad(?:sv|av|hv)\z/ } preorder($root);
is_deeply(\%pad_accesses, {'$counter' => 'padsv', '@history' => 'padav', '%weights' => 'padhv'},
    'the operation tree identifies each indexed capture');
is(${ $cv->ROOT }, ${ svref_2object($closure)->ROOT }, 'constant root identity across CV wrappers');
is(ppname($root->type), 'pp_' . $root->name, 'tree roots use the B opcode numbering');

sub local_b_optree_named {
    my $value = shift;
    return $value + 1;
}
my $named = svref_2object(\&local_b_optree_named);
ok(scalar(grep { $_->name eq 'add' } preorder($named->ROOT)), 'named CV exposes the arithmetic operation');
isa_ok(main_cv(), 'B::CV');
ok(!main_root()->isa('B::NULL'), 'main exposes its root operation');
ok(!main_start()->isa('B::NULL'), 'main exposes its first operation');
done_testing;
