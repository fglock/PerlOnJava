use strict;
use warnings;
use Test::More;

my @order;
sub argument {
    push @order, 'argument';
    return 17;
}
sub target {
    push @order, 'target';
    return sub { push @order, 'coderef' . $_[0] };
}
target()->(argument());
is_deeply(\@order, ['argument', 'target', 'coderef17'],
    'indirect calls compute arguments before the coderef');

{
    package MethodFixture;
    sub new { bless {}, shift }
    sub receive { push @order, 'method' . $_[1] }
}
sub invocant {
    push @order, 'invocant';
    return MethodFixture->new;
}

@order = ();
invocant()->receive(argument());
is_deeply(\@order, ['invocant', 'argument', 'method17'],
    'method invocants remain the first evaluated argument');

my $code = sub { push @order, 'old' . $_[0] };
sub replace_code {
    $code = sub { push @order, 'replacement' . $_[0] };
    return 23;
}
@order = ();
$code->(replace_code());
is_deeply(\@order, ['replacement23'], 'the evaluated arguments can replace the eventual coderef');

sub call_with_shift { shift->(@_[1 .. $#_]) }
sub add_two($) { 2 + shift }
is(call_with_shift(\&add_two, 0.5), 2.5,
    'an inline shift sees arguments already staged from the caller array');

my @events;
{
    package CalleeErrorGuard;
    sub new { push @events, 'created'; return bless {}, $_[0] }
    sub DESTROY { push @events, 'destroyed' }
}

sub fail_target {
    push @events, 'target';
    die "could not choose callee\n";
}

my $ok = eval { fail_target()->(CalleeErrorGuard->new); 1 };
ok(!$ok, 'failure while choosing a coderef is catchable');
is($@, "could not choose callee\n", 'caught the callee evaluation error');
is_deeply(\@events, ['created', 'target', 'destroyed'],
    'temporary arguments staged before a failing target are released during unwind');

done_testing();
