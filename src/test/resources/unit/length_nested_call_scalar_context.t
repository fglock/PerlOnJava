use strict;
use warnings;
use Test::More tests => 5;

my @contexts;
sub read_value {
    my $data = "foo\r\nbar\rbaz";
    my $buffer = \$data;
    my $want_array = wantarray;
    push @contexts, !defined($want_array) ? 'void' : $want_array ? 'list' : 'scalar';
    if ($want_array) {
        my @lines = ${$buffer} =~ /(.*?\n|.+)/sg;
        return @lines;
    }
    return ${$buffer} if defined $want_array;
    return;
}

is(length(read_value()), 12, 'nested length sees both lines');
is(shift @contexts, 'scalar', 'nested length supplies scalar context');
my $length = length(read_value());
is($length, 12, 'assigned length sees both lines');
is(shift @contexts, 'scalar', 'assigned length supplies scalar context');
is_deeply([read_value()], ["foo\r\n", "bar\rbaz"], 'list control returns both line elements');
