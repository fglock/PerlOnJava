use strict;
use warnings;
use Test::More;

# A list assignment that ends in a hash yields the assigned list only when
# the surrounding expression reads it. The hash contents must be the same in
# void, scalar, and list context.

sub in_void_context {
    my ($class, %args) = @_;
    return join ',', map { "$_=$args{$_}" } sort keys %args;
}

is(in_void_context('Class', b => 2, a => 1), 'a=1,b=2',
    'void-context assignment from @_ fills the hash');
is(in_void_context('Class'), '', 'void-context assignment of no pairs empties the hash');

my %hash = (stale => 1);
%hash = (a => 1, a => 2, b => 3);
is(join(',', map { "$_=$hash{$_}" } sort keys %hash), 'a=2,b=3',
    'void-context assignment replaces the contents and keeps the last duplicate');

my $count = (%hash = (a => 1, a => 2, b => 3));
is($count, 6, 'scalar context counts the right-hand side elements');
is(scalar(keys %hash), 2, 'scalar-context assignment stores the distinct keys');

my @assigned = (%hash = (x => 1, y => 2));
is(scalar(@assigned), 4, 'list context returns the assigned keys and values');
is_deeply({ @assigned }, { x => 1, y => 2 }, 'list context returns the stored pairs');

my $mixed_count = (my ($first, %rest) = (1, a => 2, b => 3));
is($mixed_count, 5, 'scalar context counts elements of a mixed scalar and hash target');
is($first, 1, 'the scalar target takes the first element');
is_deeply(\%rest, { a => 2, b => 3 }, 'the hash target takes the remaining pairs');

{
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    my ($head, %odd) = (1, 'key');
    is(scalar(@warnings), 1, 'an odd-sized void-context assignment still warns once');
    like($warnings[0], qr/Odd number of elements in hash assignment/,
        'the warning names the odd hash assignment');
    ok(exists $odd{key} && !defined $odd{key}, 'the unpaired key maps to undef');
}

done_testing;
