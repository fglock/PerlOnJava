use strict;
use warnings;
use Test::More;
use Scope::Upper qw(want_at :words);

our ($actual, $parent_actual, $upper_actual);

sub capture_here {
    $actual = want_at(HERE);
}

my @list_result = capture_here();
is($actual, 1, 'want_at(HERE) reports list context');

my $scalar_result = capture_here();
is($actual, '', 'want_at(HERE) reports scalar context');

capture_here();
ok(!defined($actual), 'want_at(HERE) reports void context');

sub capture_parent {
    $parent_actual = want_at(HERE);
    $upper_actual = want_at(UP);
}

sub scalar_parent {
    my $discard = capture_parent();
}

sub list_outer {
    my @discard = scalar_parent();
}

my @outer_result = list_outer();
is($parent_actual, '', 'want_at(HERE) reports the scalar parent context');
is($upper_actual, 1, 'want_at(UP) reports the enclosing list context');

sub void_outer {
    scalar_parent();
}

void_outer();
ok(!defined($upper_actual), 'want_at(UP) reports an enclosing void context');

eval { want_at(-1) };
like($@, qr/non-negative integer context depth/,
    'negative context depths are rejected');

eval { want_at('1.5') };
like($@, qr/non-negative integer context depth/,
    'fractional context depths are rejected');

ok(!defined(want_at(100)), 'depth beyond the caller stack returns undef');

done_testing();
