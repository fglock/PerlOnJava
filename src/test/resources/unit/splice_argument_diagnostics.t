use strict;
use warnings;
use Test::More;

my @values = qw(a b c);
my @warnings;
local $SIG{__WARN__} = sub { push @warnings, shift };
my $undef;

my @removed = splice(@values, $undef, 1);
is_deeply(\@removed, ['a'], 'undefined offset defaults to zero');
like(shift(@warnings), qr/^Use of uninitialized value(?: \$\w+)? in splice/, 'undefined offset warns');

@removed = splice(@values, 0, $undef);
is_deeply(\@removed, [], 'explicit undefined length defaults to zero');
like(shift(@warnings), qr/^Use of uninitialized value(?: \$\w+)? in splice/, 'undefined length warns');

{
    no warnings 'uninitialized';
    splice(@values, $undef, $undef);
}
is_deeply(\@warnings, [], 'lexically disabling uninitialized warnings covers both arguments');

splice(@values, 10, 0, 'd');
is_deeply(\@values, [qw(b c d)], 'offset beyond end inserts at the end');
like(shift(@warnings), qr/^splice\(\) offset past end of array/, 'offset beyond end warns when length was supplied');

splice(@values, 10);
is_deeply(\@warnings, [], 'offset beyond end does not warn when length was omitted');

my $ok = eval { splice(@values, -4, $undef, 'x'); 1 };
ok(!$ok, 'offset before start fails');
like($@, qr/^Modification of non-creatable array value attempted, subscript -4/, 'invalid negative offset reports the original subscript');
is_deeply(\@warnings, [], 'invalid offset is detected before examining undefined length');
is_deeply(\@values, [qw(b c d)], 'invalid offset leaves the array untouched');

@removed = splice(@values, -2, -1);
is_deeply(\@removed, ['c'], 'negative offset and length are relative to the end');
is_deeply(\@values, [qw(b d)], 'negative length preserves the final element');

done_testing;
