use strict;
use warnings;
use Scalar::Util qw(reftype);
use Test::More;

BEGIN {
    if (!eval { require Math::Random::MT; 1 }) {
        die $@ if $^X =~ m{(?:^|[\\/])jperl(?:\.bat|-exec)?\z};
        plan skip_all => 'Math::Random::MT 1.17 is required on standard Perl';
    }
    Math::Random::MT->import(qw(srand rand irand));
}

my $generator = Math::Random::MT->new(5489);
my $other = Math::Random::MT->new(5489);
is(reftype($generator), 'SCALAR', 'objects use blessed scalar references');
is($generator->get_seed, 5489, 'get_seed reports a single seed');
is($generator->irand, 3499211612, 'irand returns the unsigned initial word');
is($generator->irand, 581869302, 'each draw advances state');
is($other->irand, 3499211612, 'objects with the same seed have independent state');
$generator->irand for 3 .. 623;
is_deeply([map { $generator->irand } 1 .. 4],
    [4020325887, 4178893912, 610818241, 2787397224],
    'sequence crosses the 624-word state boundary');

is($other->set_seed(0), 0, 'zero is a valid seed');
is($other->irand, 2357136044, 'zero selects its own sequence');
is($other->set_seed(-1), 4294967295, 'negative seeds are converted to unsigned words');
is($other->irand, 419326371, 'high unsigned seeds select the correct sequence');
is($other->set_seed(1, 2, 3, 2147483648), 19650218, 'array seeding reports its bootstrap seed');
is_deeply([map { $other->irand } 1 .. 4],
    [1446608231, 1615524784, 3929958348, 816544817],
    'array seeding preserves the high bit of a seed word');

is(srand(5489), 5489, 'exported srand resets the functional generator');
is(rand(8), 8 * 3499211612 / 2**32, 'exported rand scales the next word');
is(irand(), 581869302, 'exported rand and irand use the same generator');

CORE::srand(17);
my $expected_seed = int(CORE::rand(2**32));
my $expected_next = CORE::rand();
CORE::srand(17);
is(Math::Random::MT->new->get_seed, $expected_seed, 'automatic seeding draws from CORE::rand');
is(CORE::rand(), $expected_next, 'automatic seeding consumes exactly one draw');

done_testing;
