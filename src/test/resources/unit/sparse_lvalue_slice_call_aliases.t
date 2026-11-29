use strict;
use warnings;
use Test::More;

my @source = (10, 20, 30);
my $args = sub { \@_ }->(@source[0, 2, 5]);

is(scalar @source, 6, 'evaluating sparse lvalue slice arguments extends the source');
is(scalar @$args, 3, 'callee receives one argument per selected slice element');

$$args[0] = 11;
$$args[1] = 22;
$$args[2] = 55;

is_deeply(\@source, [11, 20, 22, undef, undef, 55],
    'each sparse argument remains aliased to its source slot');

done_testing();
