use strict;
use warnings;
use Test::More tests => 2;

my $child_code = 'print "mapped-open-ok\\n";';
my $pipe;
open $pipe, '-|', $^X,
    (map { "-I$_" } grep { !ref } @INC),
    '-e', $child_code
    or die "open piped child: $!";

my $output = do { local $/; <$pipe> };
my $closed = close $pipe;

is($output, "mapped-open-ok\n", 'mapped include arguments reach the piped child');
ok($closed, 'piped child exits successfully');
