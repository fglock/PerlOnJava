use strict;
use warnings;
use Test::More tests => 6;

sub empty_args { return \@_ }
my $first = empty_args();
my $second = empty_args();
push @$first, 'first';
is_deeply($second, [], 'separate zero-argument calls keep distinct escaped arrays');
is_deeply($first, ['first'], 'the first escaped array retains its contents');

our $depth = 0;
sub recursive_empty {
    my $args = \@_;
    if ($depth++ < 2) { recursive_empty() }
    push @$args, $depth;
    return $args;
}
my $recursive = recursive_empty();
is_deeply($recursive, [3], 'recursive zero-argument calls keep separate frames');
sub fail_empty { die "expected failure\n" }
eval { fail_empty() };
like($@, qr/expected failure/, 'an exception exits a zero-argument call');
is_deeply(empty_args(), [], 'a later zero-argument call remains empty after an exception');
our @cleanup_events;
{ package ZeroArgumentCleanup; sub DESTROY { push @main::cleanup_events, scalar @{ main::empty_args() } } }
sub trigger_cleanup { my $object = bless [], 'ZeroArgumentCleanup'; return }
trigger_cleanup();
is_deeply(\@cleanup_events, [0], 'a destructor can make a reentrant zero-argument call');
