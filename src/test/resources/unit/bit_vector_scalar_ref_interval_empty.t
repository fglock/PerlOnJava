use strict;
use warnings;
use Test::More;
use Scalar::Util qw(reftype);
use Bit::Vector;

my $v = Bit::Vector->new(8);
is(ref($v), 'Bit::Vector', 'Bit::Vector->new returns blessed Bit::Vector');
is(reftype($v), 'SCALAR', 'Bit::Vector object is a SCALAR reference');
ok(defined($$v) && $$v != 0, 'Bit::Vector scalar deref is non-zero');

$v->Fill();
$v->Interval_Empty(2, 5);
is($v->bit_test(0), 1, 'bit 0 still set');
is($v->bit_test(1), 1, 'bit 1 still set');
is($v->bit_test(2), 0, 'bit 2 cleared by Interval_Empty');
is($v->bit_test(5), 0, 'bit 5 cleared by Interval_Empty');
is($v->bit_test(6), 1, 'bit 6 still set');
is($v->bit_test(7), 1, 'bit 7 still set');
is($v->Norm(), 4, 'Norm is 4 after Interval_Empty(2,5)');

eval { $v->Interval_Empty(5, 2) };
like($@, qr/minimum.*maximum/, 'Interval_Empty rejects min > max');

eval { $v->Interval_Empty(0, 8) };
like($@, qr/index out of range/, 'Interval_Empty rejects out-of-range upper');

done_testing();
