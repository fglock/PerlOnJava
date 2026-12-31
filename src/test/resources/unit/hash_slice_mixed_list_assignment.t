use strict;
use warnings;
use Test::More;

sub values_list { return ('first', 'second', 0, 'last') }

my %with_undef;
(undef, @with_undef{qw(first second)}) = values_list();
is_deeply(\%with_undef, { first => 'second', second => 0 },
    'an undef target consumes one value before the hash slice');

my ($before, $after, %with_scalars);
($before, @with_scalars{qw(first second)}, $after) = values_list();
is_deeply([$before, \%with_scalars, $after],
    ['first', { first => 'second', second => 0 }, 'last'],
    'a hash slice in a list assignment consumes exactly its keys');

my %standalone;
@standalone{qw(first second)} = values_list();
is_deeply(\%standalone, { first => 'first', second => 'second' },
    'standalone hash slice assignments remain list assignments');

my @array;
(undef, @array[1, 3], $after) = values_list();
is_deeply([\@array, $after], [[undef, 'second', undef, 0], 'last'],
    'array slices share the list assignment position rules');

my %duplicated;
(@duplicated{qw(same same)}, $after) = ('left', 'right', 'tail');
is_deeply([\%duplicated, $after], [{ same => 'right' }, 'tail'],
    'duplicate slice keys are written in order');

my @no_keys;
(@duplicated{@no_keys}, $after) = ('no keys');
is_deeply([\%duplicated, $after], [{ same => 'right' }, 'no keys'],
    'an empty dynamic slice consumes no values');

my %swap = (x => 'one', y => 'two');
(undef, @swap{qw(x y)}) = ('ignore', $swap{y}, $swap{x});
is_deeply(\%swap, { x => 'two', y => 'one' },
    'assigning a slice keeps the original right-hand-side values');

my $reference = {};
(undef, @{$reference}{qw(new key)}) = ('ignore', 'value', 0);
is_deeply($reference, { new => 'value', key => 0 },
    'reference hash slices also provide writable cells');

{
    package LocalTiedSlice;
    sub TIEHASH { bless {}, shift }
    sub STORE { $_[0]->{$_[1]} = $_[2] }
    sub FETCH { $_[0]->{$_[1]} }
}
my %tied;
tie %tied, 'LocalTiedSlice';
(@tied{qw(one two)}, $after) = ('left', 'right', 'end');
is_deeply([$tied{one}, $tied{two}, $after], ['left', 'right', 'end'],
    'mixed assignment routes slice values through tied hash stores');
untie %tied;

done_testing;
