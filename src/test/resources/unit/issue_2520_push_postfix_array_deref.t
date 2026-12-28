use strict;
use warnings;
use Test::More;

my $self = { logs => [] };
push +($self->{logs} //= [])->@*, { timestamp => 1 };

is(scalar @{$self->{logs}}, 1, 'push accepts a postfix array dereference target');
is($self->{logs}[0]{timestamp}, 1, 'push stores the value in the dereferenced array');

unshift +($self->{logs} //= [])->@*, { timestamp => 0 };

is(scalar @{$self->{logs}}, 2, 'unshift accepts a postfix array dereference target');
is($self->{logs}[0]{timestamp}, 0, 'unshift stores the value in the dereferenced array');

done_testing();
