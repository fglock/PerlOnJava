use strict;
use warnings;
use Test::More tests => 15;

# 1. Outer lexical capture and mutation
{
    my $x = 10;
    my $c = eval 'sub { $x += $_[0]; return $x }';
    is($@, '', 'eval anon closure capturing outer lexical compiles');
    is($c->(5), 15, 'outer lexical mutated via eval closure');
    is($x, 15, 'outer lexical reflects mutation');
}

# 2. Eval-local lexical capture
{
    my $c = eval 'my $n = 1; sub { $n++ }';
    is($@, '', 'eval anon closure capturing eval-local lexical compiles');
    is($c->(), 1, 'eval-local lexical first call');
    is($c->(), 2, 'eval-local lexical second call');
}

# 3. Nested closures / factory inside eval (Eval::Closure pattern)
{
    my $factory = eval 'sub { my $base = shift; return sub { $base + shift } }';
    is($@, '', 'eval factory closure compiles');
    my $add10 = $factory->(10);
    my $add20 = $factory->(20);
    is($add10->(3), 13, 'first factory instance');
    is($add20->(3), 23, 'second factory instance');
}

# 4. __SUB__ recursion
{
    my $fact = eval 'use feature "current_sub"; sub { my $n = shift; $n <= 1 ? 1 : $n * __SUB__->($n - 1) }';
    is($@, '', 'eval anon closure with __SUB__ compiles');
    is($fact->(5), 120, '__SUB__ recursion works');
}

# 5. state variable
{
    my $counter = eval 'use feature "state"; sub { state $s = 0; ++$s }';
    is($counter->() . ',' . $counter->(), '1,2', 'state variable persists across calls');
}

# 6. Signatures
{
    my $add = eval 'use feature "signatures"; no warnings "experimental::signatures"; sub ($x, $y = 10) { $x + $y }';
    is($add->(5), 15, 'signatures work in eval anon closure');
}

# 7. DESTROY cleanup of captured object
{
    my $destroyed = 0;
    {
        package DestroyProbe2591;
        sub new { bless {}, shift }
        sub DESTROY { $destroyed++ }
    }
    {
        my $c = eval 'my $obj = DestroyProbe2591->new; sub { ref($obj) }';
        is($c->(), 'DestroyProbe2591', 'closure uses captured object');
    }
    is($destroyed, 1, 'captured object destroyed when eval closure goes out of scope');
}
