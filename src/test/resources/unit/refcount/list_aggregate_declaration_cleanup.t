use strict;
use warnings;
use Scalar::Util qw(weaken);
use Test::More;

{
    package AggregateLifetime;
    sub DESTROY { push @main::destroyed, $_[0]{kind} }
}

our @destroyed;
sub owns_aggregates_despite_weak_arguments {
    {
        my ($array_tag, @owned);
        ($array_tag, @owned) = ('owned', bless {kind => 'array'}, 'AggregateLifetime');
        $_[0] = \@owned;
        weaken($_[0]);
        ok defined($_[0]), 'the current frame owns the array until lexical exit';
    }
    ok !defined($_[0]), 'the weak argument does not keep the owned array live';
    is_deeply(\@destroyed, ['array'], 'array object was destroyed at block exit');

    {
        my ($hash_tag, %owned);
        ($hash_tag, %owned) = ('owned', member => bless {kind => 'hash'}, 'AggregateLifetime');
        $_[0] = \%owned;
        weaken($_[0]);
        ok defined($_[0]), 'the current frame owns the hash until lexical exit';
    }
    ok !defined($_[0]), 'the weak argument does not keep the owned hash live';
    is_deeply(\@destroyed, ['array', 'hash'], 'hash object was destroyed at block exit');
}

my $alias;
owns_aggregates_despite_weak_arguments($alias);
ok !defined($alias), 'the caller sees the weak arguments cleared through its scalar alias';
sub aliases_caller_aggregates {
    no warnings 'experimental::refaliasing';
    use feature 'refaliasing';
    {
        my ($array_tag, @array_alias);
        my ($hash_tag, %hash_alias);
        \@array_alias = $_[0];
        \%hash_alias = $_[1];
        push @array_alias, 'borrowed';
        $hash_alias{access} = 'borrowed';
    }
}

my @caller_array = ('original');
my %caller_hash = (access => 'original');
my $weak_array = \@caller_array;
my $weak_hash = \%caller_hash;
weaken($weak_array);
weaken($weak_hash);
aliases_caller_aggregates(\@caller_array, \%caller_hash);
is_deeply($weak_array, ['original', 'borrowed'], 'borrowed array keeps its original owner');
is_deeply($weak_hash, {access => 'borrowed'}, 'borrowed hash keeps its original owner');
done_testing();
