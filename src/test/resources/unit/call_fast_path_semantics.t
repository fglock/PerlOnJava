use strict;
use warnings;
use Test::More tests => 9;

sub mutate_argument { $_[0] += 3 }
my $value = 4;
mutate_argument($value);
is($value, 7, 'direct calls preserve argument aliases');

our $void_seen = 0;
sub context_probe {
    if (!defined wantarray) { $void_seen++; return }
    return wantarray ? ('first', 'second') : 'scalar';
}
my @list = context_probe();
is_deeply(\@list, ['first', 'second'], 'list context reaches the callee');
is(scalar context_probe(), 'scalar', 'scalar context reaches the callee');
context_probe();
is($void_seen, 1, 'void context reaches the callee');

sub recursive_sum { my ($n) = @_; return $n ? $n + recursive_sum($n - 1) : 0 }
is(recursive_sum(4), 10, 'recursive calls retain independent argument frames');

our $dynamic = 'outer';
sub die_with_local { local $dynamic = 'inner'; die "failure\n" }
eval { die_with_local() };
like($@, qr/failure/, 'exception crosses the call boundary');
is($dynamic, 'outer', 'local value is restored after an exception');

{
    package FastPathParentA;
    sub value { 'a' }
    package FastPathParentB;
    sub value { 'b' }
    package FastPathChild;
    our @ISA = ('FastPathParentA');
}
my $object = bless {}, 'FastPathChild';
sub inherited_value { $object->value() }
is(inherited_value(), 'a', 'method call resolves the original parent');
@FastPathChild::ISA = ('FastPathParentB');
is(inherited_value(), 'b', 'method call observes a changed parent');
