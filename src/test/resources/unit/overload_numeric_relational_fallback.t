use strict;
use warnings;
use Test::More;

{
    package DefaultNumberOverload;
    use overload '0+' => sub { 2 }, '""' => sub { '2' };
}
{
    package AllowNumberOverload;
    use overload fallback => 1, '0+' => sub { 2 };
}
{
    package DenyNumberOverload;
    use overload fallback => 0, '0+' => sub { 2 };
}
{
    package SpaceshipOverload;
    use overload '<=>' => sub {
        my ($self, $other, $swapped) = @_;
        return $swapped ? $other <=> 2 : 2 <=> $other;
    };
}
{
    package NomethodComparison;
    use overload 'nomethod' => sub { join(':', $_[3], $_[2] ? 'swapped' : 'ordinary') };
}
{
    package DirectComparison;
    use overload '>' => sub { 1 };
}

my $object = bless {}, 'DefaultNumberOverload';
my @operators = (
    ['<',  sub { $_[0] < $_[1] }],
    ['<=', sub { $_[0] <= $_[1] }],
    ['>',  sub { $_[0] > $_[1] }],
    ['>=', sub { $_[0] >= $_[1] }],
);
for my $case (@operators) {
    my ($symbol, $compare) = @$case;
    eval { $compare->($object, 3) };
    like($@, qr/Operation "\Q$symbol\E": no method found/, "$symbol rejects default fallback on the left");
    eval { $compare->(3, $object) };
    like($@, qr/Operation "\Q$symbol\E": no method found/, "$symbol rejects default fallback on the right");
}

my $allow = bless {}, 'AllowNumberOverload';
ok($allow < 3, 'explicit fallback permits ordinary numeric conversion');
ok(3 > $allow, 'explicit fallback can apply to the right operand');

my $deny = bless {}, 'DenyNumberOverload';
eval { my $ignored = $deny < 3 };
like($@, qr/Operation "<": no method found/, 'explicitly disabled fallback still throws');

my $spaceship = bless {}, 'SpaceshipOverload';
ok($spaceship <= 3, 'less-than-or-equal is derived from spaceship');
ok(3 > $spaceship, 'greater-than is derived from spaceship with swapped operands');

my $nomethod = bless {}, 'NomethodComparison';
is($nomethod >= 3, '>=:ordinary', 'nomethod receives the requested comparison');
is(3 < $nomethod, '<:swapped', 'nomethod receives the swapped operand flag');

my $direct = bless {}, 'DirectComparison';
ok($direct > 3, 'a direct overload still takes precedence');
ok(2 < 3, 'ordinary numbers still compare normally');

done_testing;
