use strict;
use warnings;
use Test::More;
use Guard;

my @order;
{
    scope_guard { push @order, 'first' };
    scope_guard { push @order, 'second' };
    is_deeply(\@order, [], 'scope guards wait for scope exit');
}
is_deeply(\@order, [qw(second first)], 'scope guards run in LIFO order');

my $runs = 0;
my $guard = guard { ++$runs };
my $copy = $guard;
undef $guard;
is($runs, 0, 'guard object remains active while another reference exists');
undef $copy;
is($runs, 1, 'guard object runs when its last reference is released');

my $cancelled_runs = 0;
my $cancelled = guard { ++$cancelled_runs };
Guard::cancel($cancelled);
undef $cancelled;
is($cancelled_runs, 0, 'cancel disables the guard callback');

my @cleanup_errors;
my $prior_error = 'existing error';
{
    local $Guard::DIED = sub { push @cleanup_errors, "$@" };
    local $@ = $prior_error;
    {
        scope_guard { die "cleanup failed\n" };
    }
    is($@, $prior_error, 'scope guard restores the prior $@');
}
is_deeply(\@cleanup_errors, ["cleanup failed\n"], 'cleanup exceptions go to Guard::DIED');

my $body_error = '';
my $during_unwind = 0;
{
    local $Guard::DIED = sub { push @cleanup_errors, "$@" };
    eval {
        scope_guard { ++$during_unwind };
        die "body failed\n";
    };
    $body_error = $@;
}
is($body_error, "body failed\n", 'scope guard preserves an exception being unwound');
is($during_unwind, 1, 'scope guard runs while the scope unwinds');

my @last_events;
{
    scope_guard { push @last_events, 'cleanup' };
    last;
}
is_deeply(\@last_events, ['cleanup'], 'scope guard runs on last out of a block');

my @die_events;
{
    local $SIG{__DIE__} = sub { push @die_events, 'SIG' };
    local $Guard::DIED = sub { push @die_events, 'Guard' };
    scope_guard { die "cleanup die handler test\n" };
}
is_deeply(\@die_events, ['Guard'], 'cleanup die is routed through Guard::DIED');

my $exit_script = q{
    use Guard;
    our $guard_ran = 0;
    END { $? = $guard_ran ? 0 : 11 }
    scope_guard { $guard_ran = 1 };
    exit 0;
};
my $exit_status = system($^X, '-e', $exit_script);
is($exit_status, 0, 'scope guard runs before END blocks on exit');

done_testing();
