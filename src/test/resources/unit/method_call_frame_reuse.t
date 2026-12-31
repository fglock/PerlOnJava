use strict;
use warnings;
use Test::More;

# Method-call staging frames, void-context postfix updates, and warning
# scope handling across calls. Each case is plain Perl behavior.

package Counter;
my @destroyed;
sub new { my ($class, %args) = @_; return bless {%args, n => 0}, $class }
sub bump { $_[0]->{n}++; $_[0]->{n}-- ; $_[0]->{n}++; $_[0]->{n} }
sub keep_args { my $self = shift; push @{ $self->{kept} }, \@_; return scalar @_ }
sub nested { my ($self, $depth) = @_; return $depth <= 0 ? 0 : 1 + $self->nested($depth - 1) }
sub dies { die "method died\n" }
sub replace_invocant { $_[0] = 'replaced'; return defined $_[0] ? $_[0] : 'undef' }
sub through_closure { my ($self, $code) = @_; $code->(); return defined $_[0] ? 'defined' : 'undef' }
sub second_arg_alias { $_[1] = 'set by callee'; return 1 }
sub DESTROY { push @destroyed, $_[0]{name} if defined $_[0]{name} }

package Tied;
sub TIESCALAR { my ($class, $value) = @_; return bless { value => $value, stores => 0 }, $class }
sub FETCH { $_[0]{value} }
sub STORE { $_[0]{stores}++; $_[0]{value} = $_[1] }

package Warner;
use warnings::register;
sub check { warnings::warnif('Warner', 'warner category'); return 1 }

package main;

{
    my %h = (s => 'az', u => undef, i => 5);
    $h{s}++;
    $h{u}++;
    $h{i}--;
    $h{new}++;
    $h{neg}--;
    is($h{s}, 'ba', 'void postfix ++ keeps magic string increment on a hash element');
    is($h{u}, 1, 'void postfix ++ on an undefined hash element');
    is($h{i}, 4, 'void postfix -- on a hash element');
    is($h{new}, 1, 'void postfix ++ autovivifies a missing hash element');
    is($h{neg}, -1, 'void postfix -- autovivifies a missing hash element');
    my @a = (1, 'Zz');
    $a[0]++;
    $a[1]++;
    $a[5]--;
    is_deeply(\@a, [2, 'AAa', undef, undef, undef, -1], 'void postfix updates on array elements');
    my $old = $h{i}++;
    is($old, 4, 'postfix ++ in scalar context still returns the old value');
    is($h{i}, 5, 'postfix ++ in scalar context still increments');
}

{
    tie my $t, 'Tied', 41;
    $t++;
    is($t, 42, 'void postfix ++ on a tied scalar stores the incremented value');
    is(tied($t)->{stores}, 1, 'void postfix ++ on a tied scalar stores once');
    $t--;
    is($t, 41, 'void postfix -- on a tied scalar');
}

{
    my $copies = 0;
    my $increments = 0;
    {
        package Ov;
        use overload
            '++' => sub { $increments++; $_[0]{v}++; $_[0] },
            '=' => sub { $copies++; bless { v => $_[0]{v} }, 'Ov' },
            '""' => sub { $_[0]{v} };
    }
    my $o = bless { v => 1 }, 'Ov';
    my $alias = $o;
    $o++;
    is($o->{v}, 2, 'void postfix ++ uses the overloaded increment');
    is($alias->{v}, 1, 'void postfix ++ copies a shared overloaded object first');
    is($increments, 1, 'overloaded ++ runs once in void context');
    is($copies, 1, 'copy constructor runs once for a shared object in void context');
}

{
    my $object = Counter->new(name => 'frames');
    my $total = 0;
    $total += $object->bump for 1 .. 50;
    is($total, 1275, 'repeated cached calls see updated hash fields');

    my $count = $object->keep_args('a', 'b');
    $object->keep_args('c');
    $object->keep_args('d', 'e', 'f');
    is($count, 2, 'arguments are counted after shift');
    is_deeply($object->{kept}, [['a', 'b'], ['c'], ['d', 'e', 'f']],
        'escaped @_ arrays keep their own contents across later calls');

    is($object->nested(25), 25, 'recursive method calls with the same argument count');
    ok(!eval { $object->dies; 1 }, 'a dying method propagates its exception');
    is($@, "method died\n", 'exception text is preserved');
    is($object->nested(3), 3, 'calls after an exception still receive their arguments');

    my $target = 'unchanged';
    $object->second_arg_alias($target);
    is($target, 'set by callee', 'a variable argument stays aliased in @_');
}
is_deeply(\@destroyed, ['frames'], 'object is destroyed once after reused call frames');
@destroyed = ();

{
    my $object = Counter->new(name => 'replace');
    is($object->replace_invocant, 'replaced', 'assignment to $_[0] is visible inside the method');
    is($object, 'replaced', 'assignment to $_[0] replaces the caller variable');
    is_deeply(\@destroyed, ['replace'], 'replaced invocant is destroyed by the time the call returns');
}
@destroyed = ();

{
    my $object = Counter->new(name => 'closure');
    my $result = $object->through_closure(sub { undef $object });
    is($result, 'undef', '$_[0] reflects the caller variable undefined during the call');
    ok(!defined $object, 'the caller variable stays undefined');
    is_deeply(\@destroyed, ['closure'], 'object is destroyed by the time the call returns');
}
@destroyed = ();

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };
    {
        use warnings;
        Warner::check();
    }
    {
        no warnings 'Warner';
        Warner::check();
    }
    {
        no warnings;
        Warner::check();
    }
    is(scalar(@warnings), 1, 'warnif follows the caller scope for each call');
    like($warnings[0] // '', qr/warner category/, 'enabled caller scope warns');
}

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };
    my $undef_sum = sub { my $u; return 1 + $u };
    {
        use warnings;
        $undef_sum->();
        {
            no warnings 'uninitialized';
            $undef_sum->();
        }
        $undef_sum->();
    }
    is(scalar(@warnings), 3, 'callee lexical warnings do not depend on the caller scope');
}

done_testing();
