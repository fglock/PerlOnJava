use strict;
use warnings;
use Test::More tests => 2;

my $value;
{
    no warnings 'portable';
    $value = hex('ffffffffffffffff');
}
{
    use integer;
    is($value & 1, 1, 'unsigned high-bit hex result retains its low bits');
    is(sprintf('%x', $value), 'ffffffffffffffff',
        'unsigned 64-bit hex result retains all bits when formatted');
}
