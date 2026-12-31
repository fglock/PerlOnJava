use strict;
use warnings;
use Scope::Upper qw(:words reap);
use Test::More;

my @events;

sub register_for_caller {
    reap { push @events, 'caller callback' } SCOPE(1);
    push @events, 'helper body';
}

{
    register_for_caller();
    push @events, 'caller body';
    is_deeply(\@events, ['helper body', 'caller body'],
        'SCOPE(1) selects the calling block rather than the helper exit');
    reap { push @events, 'here callback' } HERE;
    reap { push @events, 'default callback' };
}
is_deeply(\@events, ['helper body', 'caller body',
    'default callback', 'here callback', 'caller callback'],
    'callbacks execute in LIFO order alongside default and HERE registrations');

my $context;
eval {
    reap { $context = wantarray; push @events, 'exception callback' };
    die "outside failure\n";
};
is($@, "outside failure\n", 'reap retains the original exception');
is($events[-1], 'exception callback', 'the callback also runs when the scope unwinds');
ok(!defined $context, 'reap invokes the callback in void context');

our $label = 'outer value';
my @seen;
sub register_with_local {
    reap { push @seen, $label } SCOPE(1);
}
{
    local $label = 'before callback';
    register_with_local();
    local $label = 'after callback';
    reap { push @seen, $label };
}
is_deeply(\@seen, ['after callback', 'before callback'],
    'caller registration keeps its position among the target scope localizations');
is($label, 'outer value', 'the original localization is restored');

sub callback_result {
    return 'normal return';
}

my $callback_result;
{
    reap { $callback_result = callback_result() };
}
is($callback_result, 'normal return', 'reap invokes ordinary subroutines from its callback');

done_testing;
