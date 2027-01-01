use strict;
use warnings;
use Test::More tests => 9;

{
    my $a;
    $$a[0, 2] = (3, 5);
    is(scalar(@$a), 3, '$$a[0,2] = (3,5) autovivifies array of length 3');
    is(join(',', map { defined $_ ? $_ : '' } @$a), ',,5', '$$a[0,2] = (3,5) sets index 2 to 5');
}

{
    my $a;
    $a->[0, 2] = (3, 5);
    is(scalar(@$a), 3, '$a->[0,2] = (3,5) autovivifies array of length 3');
    is(join(',', map { defined $_ ? $_ : '' } @$a), ',,5', '$a->[0,2] = (3,5) sets index 2 to 5');
}

{
    my $a = [10, 20, 30];
    is(scalar($$a[0, 2]), 30, '$$a[0,2] in scalar context returns last index element');
    is(join(',', $$a[0, 2]), '30', '$$a[0,2] in list context returns single element (not slice)');
    is(scalar($a->[0, 2]), 30, '$a->[0,2] in scalar context returns last index element');
    is(join(',', $a->[0, 2]), '30', '$a->[0,2] in list context returns single element (not slice)');
}

{
    my %x = (2 => 7, 3 => 8, 1 => 6);
    (@x{2, 3}, $x{1}) = (@x{3, 2}, 9);
    is("[@x{1, 2, 3}]", '[9 8 7]', 'hash slice followed by scalar element in list assignment LHS');
}
