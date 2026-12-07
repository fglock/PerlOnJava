use strict;
use warnings;
use Test::More;

our @events;
our $readonly_error;
{
    package IntegerAddAssignmentLifetime::Object;
    sub DESTROY { push @main::events, 'destroy' }
}
{
    package IntegerAddAssignmentLifetime::ReadonlyArgument;
    sub DESTROY {
        my $first = 1;
        my $second = 2;
        eval { $_[0] = $first + $second };
        $main::readonly_error = $@;
    }
}

my $left = 40;
my $right = 2;
my $cell = bless {}, 'IntegerAddAssignmentLifetime::Object';
$cell = $left + $right;
is_deeply(\@events, ['destroy'], 'overwriting an object releases it during assignment');
is($cell, 42, 'the integer result replaces the object');

my $alias = \$left;
$left = $left + $right;
is($$alias, 42, 'assignment updates an aliased integer cell');
$left = $left + $left;
is($$alias, 84, 'both operands can alias the destination');

my $max = 9223372036854775807;
my $one = 1;
my $wide = $max + $one;
is("$wide", '9223372036854775808', 'addition falls back for signed overflow');

{
    my $object = bless {}, 'IntegerAddAssignmentLifetime::ReadonlyArgument';
}
like($readonly_error, qr/read.only/, 'addition cannot overwrite the read-only DESTROY argument');

done_testing;
