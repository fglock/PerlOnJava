use strict;
use warnings;
use Test::More;
use List::Util qw(shuffle sample);

{
    my $calls = 0;
    local $List::Util::RAND = sub { $calls++; 0.1 };
    is_deeply([shuffle(1..10)], [10,3,4,5,6,7,8,9,1,2], 'shuffle honors $List::Util::RAND');
    ok($calls > 0, 'shuffle invoked $List::Util::RAND');

    $calls = 0;
    my @s1 = sample(5, 1..10);
    ok($calls > 0, 'sample invoked $List::Util::RAND');
    my @s2 = sample(5, 1..10);
    is_deeply(\@s1, \@s2, 'sample with constant $List::Util::RAND is deterministic');
    is(scalar(@s1), 5, 'sample returns requested count');
}

{
    my $seq = 0;
    local $List::Util::RAND = sub {
        $seq = ($seq + 0.37) % 1;
        return $seq;
    };
    my @r1 = shuffle(1..10);
    $seq = 0;
    my @r2 = shuffle(1..10);
    is_deeply(\@r1, \@r2, 'shuffle with deterministic $List::Util::RAND is repeatable');
}

is($List::Util::RAND, undef, '$List::Util::RAND is undef after local scope exits');
my @default_shuffled = sort { $a <=> $b } shuffle(1..10);
is_deeply(\@default_shuffled, [1..10], 'shuffle works with default RNG after local scope exits');

done_testing();
