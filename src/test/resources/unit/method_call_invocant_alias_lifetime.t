use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

# Cached method dispatch stages the invocant and arguments in one call
# frame and then enters the callee's @_ frame. These checks cover the
# Perl-visible aliasing and lifetime behavior across that boundary.

my @destroyed;

package Counter;
sub new { my ($class, %args) = @_; return bless {%args}, $class }
sub name { $_[0]{name} }
sub shift_then_alias { my $self = shift; $_[0] = $self->{name}; return $self }
sub assign_invocant_alias { $_[0] = 'replaced'; return 1 }
sub goto_target { $_[1] = "$_[0]{name}-via-goto"; return ref $_[0] }
sub goto_source { goto &goto_target }
sub copy_self { my $self = shift; return $self->{name} }
sub weak_copy {
    my $self = shift;
    my $weak = $self;
    Scalar::Util::weaken($weak);
    return defined $weak ? 1 : 0;
}
sub DESTROY { push @destroyed, $_[0]{name} }

package Child;
our @ISA = ('Counter');

package main;

{
    my $object = Counter->new(name => 'alias');
    my $target = 'unchanged';
    my $returned = $object->shift_then_alias($target);
    is($target, 'alias', 'shift leaves the next argument aliased to the caller variable');
    is($returned, $object, 'shifted invocant copy refers to the same object');
}
is_deeply(\@destroyed, ['alias'], 'object is destroyed once its lexical leaves scope');
@destroyed = ();

{
    my $object = Counter->new(name => 'goto');
    my $out = '';
    is($object->goto_source($out), 'Counter', 'goto &sub keeps the invocant as $_[0]');
    is($out, 'goto-via-goto', 'goto &sub keeps later arguments aliased');
    ok(defined $object && ref $object eq 'Counter', 'invocant variable survives goto &sub');
}
is_deeply(\@destroyed, ['goto'], 'goto &sub does not retain the invocant after scope exit');
@destroyed = ();

{
    my $object = Counter->new(name => 'assign');
    $object->assign_invocant_alias;
    is($object, 'replaced', 'assigning $_[0] updates the invocant variable');
    is_deeply(\@destroyed, ['assign'], 'replaced invocant is destroyed after the call');
}
@destroyed = ();

{
    my $object = Child->new(name => 'loop');
    my $total = 0;
    for (1 .. 200) {
        $total++ if $object->copy_self eq 'loop';
    }
    is($total, 200, 'inherited cached method sees the same invocant on every call');
    is($object->weak_copy, 1, 'weak copy of the invocant stays defined while the caller holds it');
    is_deeply(\@destroyed, [], 'repeated cached calls do not destroy a live invocant');
}
is_deeply(\@destroyed, ['loop'], 'invocant is destroyed once after repeated cached calls');
@destroyed = ();

# Warning scope must follow each callee even when an implicit-topic loop
# rebinds $_ on every iteration around the calls.
package WarnOn;
use warnings;
sub new { bless {}, shift }
sub add_undef { my $u; return 1 + $u }

package WarnOff;
no warnings;
sub new { bless {}, shift }
sub add_undef { my $u; return 1 + $u }

package main;

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, $_[0] };
    my ($on, $off) = (WarnOn->new, WarnOff->new);
    for (1 .. 3) {
        $on->add_undef;
        $off->add_undef;
    }
    is(scalar(@warnings), 3, 'only the method compiled with warnings enabled warns');
    like($warnings[0] // '', qr/uninitialized/, 'warning comes from the uninitialized addition');
    {
        no warnings;
        @warnings = ();
        for (1 .. 2) { $on->add_undef }
        is(scalar(@warnings), 2, 'caller no warnings does not disable warnings in the callee');
    }
}

done_testing();
