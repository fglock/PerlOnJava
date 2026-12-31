use strict;
use warnings;
use Test::More;
use Bit::Vector;

my $v = Bit::Vector->new_Bin(8, '1010');
is($v->to_Bin(), '00001010', 'new_Bin zero-pads on the left');

$v->from_Bin('111100001111');
is($v->to_Bin(), '00001111', 'from_Bin truncates excess high bits');

eval { $v->from_Bin('102') };
like($@, qr/input string syntax error/, 'from_Bin rejects non-binary characters');

my $a = Bit::Vector->new_Bin(8, '11001100');
my $b = Bit::Vector->new_Bin(8, '10101010');
my $c = Bit::Vector->new(8);

$c->Or($a, $b);
is($c->to_Bin(), '11101110', 'Or computes bitwise OR');

$c->Xor($a, $b);
is($c->to_Bin(), '01100110', 'Xor computes bitwise XOR');

ok($a->equal(Bit::Vector->new_Bin(8, '11001100')), 'equal returns true for identical vectors');
ok(!$a->equal($b), 'equal returns false for different vectors');

my $small = Bit::Vector->new(4);
eval { $a->equal($small) };
like($@, qr/size mismatch/, 'equal croaks on size mismatch');

eval { $c->Or($a, $small) };
like($@, qr/size mismatch/, 'Or croaks on size mismatch');

eval { $c->Xor($a, $small) };
like($@, qr/size mismatch/, 'Xor croaks on size mismatch');

done_testing();
