use strict;
use warnings;
use Test::More;
use List::Util qw(sum);

BEGIN {
    if (!eval { require Math::Random; 1 }) {
        die $@ if $^X =~ m{(?:^|[\\/])jperl(?:\.bat|-exec)?\z};
        plan skip_all => 'Math::Random 0.75 is required on standard Perl';
    }
    Math::Random->import(':all');
}

my $phrase = 'En arkhe en ho Logos';
my @initial = (964304455, 841103996);
is_deeply([random_seed_from_phrase($phrase)], \@initial, 'default phrase mapping');
is(scalar(random_seed_from_phrase($phrase)), $initial[1], 'scalar phrase lookup returns the second seed');
is_deeply([random_seed_from_phrase("$phrase ")], \@initial, 'trailing ASCII spaces do not affect the seed');
is_deeply([random_seed_from_phrase("$phrase\0ignored")], \@initial, 'phrase input ends at the first NUL');
random_set_seed_from_phrase($phrase);
is_deeply([random_get_seed()], \@initial, 'set phrase initializes both seed components');
is(scalar(random_get_seed()), $initial[1], 'scalar seed query returns the second seed');
is_deeply([map { random_integer() } 1 .. 5],
    [80410580, 740459568, 1191184299, 1102133314, 2011579221],
    'raw generator sequence');
is_deeply([random_get_seed()], [1930097044, 2066001385], 'state after five draws');

random_set_seed(@initial);
my @uniform = map { sprintf '%.12f', $_ } random_uniform(3, 0, 1.5);
is_deeply(\@uniform, [qw(0.056166143517 0.517205053923 0.832032654073)], 'seeded uniform draws');
is_deeply([random_uniform_integer(3, 1, 999999)], [134416, 581232, 488982],
    'seeded integer draws');
is_deeply([random_permutation(qw(A 2 c iv E 6 g viii))], [qw(A g E 6 viii 2 c iv)],
    'seeded forward permutation');

random_set_seed(@initial);
is(scalar(random_uniform_integer(1, -4, -4)), -4, 'fixed integer range returns the endpoint');
is_deeply([random_get_seed()], \@initial, 'fixed integer range does not consume a draw');
is(scalar(random_uniform(1, 4, 4)), 4, 'fixed floating range returns the endpoint');
isnt(scalar(random_get_seed()), $initial[1], 'fixed floating range advances the stream');

random_set_seed(@initial);
is(random_set_generator_num(32), 1, 'change to stream 32');
is_deeply([random_get_seed()], [1048490602, 1066260845], 'stream 32 start');
random_advance_state(30);
is_deeply([random_get_seed()], [1386188234, 29846339], 'jump by one block');
random_set_generator_num(1);
is_deeply([random_get_seed()], \@initial, 'stream 1 retains its position');

random_set_seed(@initial);
my @exponential = map { sprintf '%.12f', $_ } random_exponential(6, 1);
is_deeply(\@exponential, [qw(2.970799783937 1.072360657688 0.109376872097
    0.026441676192 0.291620492663 1.613006264013)], 'seeded exponential draws');

random_set_seed(@initial);
my @normal = map { sprintf '%.10f', $_ } random_normal(6);
is_deeply(\@normal, [qw(0.0546754756 0.9471572650 -0.0980172441 -2.3364147216
    1.3106667788 1.3827085777)], 'normal sampling preserves seeded center and tail draws');
is_deeply([random_get_seed()], [1696251579, 766915970], 'normal sampling advances by the native draw count');

for my $distribution (
    [\&random_normal, [2, 3], sub { 1 }, 'normal'],
    [\&random_beta, [2, 3], sub { $_[0] >= 0 && $_[0] <= 1 }, 'beta'],
    [\&random_chi_square, [5], sub { $_[0] > 0 }, 'chi square'],
    [\&random_noncentral_chi_square, [5, 0.5], sub { $_[0] > 0 }, 'noncentral chi square'],
    [\&random_f, [5, 8], sub { $_[0] > 0 }, 'F'],
    [\&random_noncentral_f, [5, 8, 0.5], sub { $_[0] > 0 }, 'noncentral F'],
    [\&random_gamma, [3, 0.5], sub { $_[0] > 0 }, 'gamma'],
    [\&random_binomial, [100, 0.45], sub { $_[0] >= 0 && $_[0] <= 100 && int($_[0]) == $_[0] }, 'binomial'],
    [\&random_poisson, [555], sub { $_[0] >= 0 && int($_[0]) == $_[0] }, 'Poisson'],
    [\&random_negative_binomial, [10, 0.63], sub { $_[0] >= 0 && int($_[0]) == $_[0] }, 'negative binomial'],
) {
    my ($draw, $arguments, $in_range, $label) = @$distribution;
    random_set_seed(@initial);
    my @observations = $draw->(6, @$arguments);
    is(scalar(@observations), 6, "$label list count");
    is(scalar(grep { $in_range->($_) } @observations), 6, "$label sample domain");
    random_set_seed(@initial);
    is(scalar($draw->(20, @$arguments)), $observations[0], "$label scalar draw replays first sample");
}

my @categories = random_multinomial(100, 0.2, 0.3, 0.5);
is(scalar(@categories), 3, 'multinomial reports all categories');
is(sum(@categories), 100, 'multinomial counts sum to the trial count');

my @args = (2, 3, [1, 0.6], [0.6, 1]);
random_set_seed(@initial);
my @observations = random_multivariate_normal(256, @args);
is(scalar(@observations), 256, 'multivariate observation count');
is(scalar(grep { @$_ == 2 } @observations), 256, 'multivariate observation size');
my @means = map { my $i = $_; sum(map { $_->[$i] } @observations) / @observations } 0, 1;
cmp_ok(abs($means[0] - 2), '<', 0.3, 'multivariate first mean');
cmp_ok(abs($means[1] - 3), '<', 0.3, 'multivariate second mean');
my $covariance = sum(map { ($_->[0] - $means[0]) * ($_->[1] - $means[1]) } @observations) / @observations;
cmp_ok(abs($covariance - 0.6), '<', 0.3, 'multivariate covariance');
random_set_seed(@initial);
is_deeply(scalar(random_multivariate_normal(99, @args)), $observations[0],
    'multivariate scalar draw replays the first observation');

done_testing;
