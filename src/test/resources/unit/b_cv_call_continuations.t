use strict;
use warnings;
use B qw(OPf_KIDS svref_2object);
use Test::More;

sub leaf { 'x' }
sub two_calls { leaf() . leaf() }

sub calls_in {
    my ($op) = @_;
    return () if $op->isa('B::NULL');
    my @calls = $op->name eq 'entersub' ? ($op) : ();
    if ($op->flags & OPf_KIDS) {
        for (my $child = $op->first; $$child; $child = $child->sibling) {
            push @calls, calls_in($child);
        }
    }
    return @calls;
}

my @calls = calls_in(svref_2object(\&two_calls)->ROOT);
is(scalar @calls, 2, 'the source statement has two subroutine calls');
my ($first, $second) = map { $_->next } @calls;
is($first && $first->name, 'pushmark', 'the first call resumes at the second argument frame');
is($second && $second->name, 'concat', 'the second call resumes at the enclosing expression');
ok($first && $second && $$first != $$second, 'resumptions have distinct operation identities');

done_testing;
