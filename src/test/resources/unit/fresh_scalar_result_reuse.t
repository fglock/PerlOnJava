use strict;
use warnings;
use Test::More;

# A subroutine whose result is a fresh arithmetic value may return it
# without a copy. A later call must still copy a result that aliases a
# variable, even when it reuses the same internal result wrapper.

our $global = 1;
sub fresh_sum { my ($self, $n) = @_; $self->{x} += $n; return $self->{x} + $n }
sub global_value { $global }
sub tick { $_[0]->{x}++; $_[0]->{x} + 1 }
sub lexical_value { my $v = 3; $v }

my $object = { x => 0 };
my (@sums, @after_fresh, @after_tick);
for my $round (1 .. 3) {
    my $sum = fresh_sum($object, 1);
    push @sums, $sum;
    my $ref = \ scalar(global_value());
    $$ref = 7;
    push @after_fresh, $global;
}
for my $round (1 .. 3) {
    tick($object);
    my $ref = \ scalar(global_value());
    $$ref = 9;
    push @after_tick, $global;
}
is_deeply(\@sums, [2, 3, 4], 'fresh sums');
is_deeply(\@after_fresh, [1, 1, 1], 'returned global is a copy after a fresh sum');
is_deeply(\@after_tick, [1, 1, 1], 'returned global is a copy after an element sum');

my @refs = map { \ scalar(tick($object)) } 1 .. 3;
isnt($refs[0], $refs[1], 'each arithmetic result is a distinct scalar');
is(${ $refs[1] } - ${ $refs[0] }, 1, 'arithmetic results keep their values');
${ $refs[0] } = 100;
isnt(${ $refs[1] }, 100, 'arithmetic results do not alias each other');

my $lex = \ scalar(lexical_value());
$$lex = 5;
is(lexical_value(), 3, 'lexical result is copied');

{
    package FreshResultOverload;
    my $destroyed = 0;
    use overload '+' => sub { bless { n => $_[0]{n} + (ref $_[1] ? $_[1]{n} : $_[1]) }, __PACKAGE__ },
        fallback => 1;
    sub DESTROY { $destroyed++ }
    sub destroyed { $destroyed }
}
sub overloaded_sum { $_[0]->{a} + $_[0]->{b} }
{
    my $pair = { a => bless({ n => 2 }, 'FreshResultOverload'), b => 3 };
    my $sum = overloaded_sum($pair);
    is(ref $sum, 'FreshResultOverload', 'overloaded arithmetic returns its object');
    is($sum->{n}, 5, 'overloaded result value');
    is(FreshResultOverload::destroyed(), 0, 'returned overload object stays alive');
    undef $sum;
    is(FreshResultOverload::destroyed(), 1, 'returned overload object is destroyed once');
}

sub string_difference { $_[0]->{s} - 0 }
{
    my $value = string_difference({ s => '12' });
    is($value, 12, 'numeric result of a string operand');
}

done_testing();
