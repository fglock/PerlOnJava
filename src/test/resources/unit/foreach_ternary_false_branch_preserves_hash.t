use strict;
use warnings;
use Test::More tests => 3;

my $condition = {
    -and => [ artistid => 1, charfield => undef, { rank => 13 } ],
};

for my $value (
    ( (keys %{$condition} == 1 and $condition->{-or})
        ? ( ref $condition->{-or} eq 'HASH'
            ? [ map { $_ => $condition->{-or}{$_} } sort keys %{$condition->{-or}} ]
            : $condition->{-or}
        )
        : ()
    )
) {
    fail 'the false ternary branch should not produce a foreach item';
}

ok !exists $condition->{-or}, 'a missing key read in a false ternary branch does not add a hash entry';
is_deeply [sort keys %{$condition}], ['-and'], 'the hash keeps only its original key';

my $entry = { value => 'before' };
for my $value ($entry->{value}) {
    $value = 'after';
}
is $entry->{value}, 'after', 'foreach preserves aliases for direct hash-element values';
