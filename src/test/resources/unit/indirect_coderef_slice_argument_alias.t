use strict;
use warnings;
use Test::More;
use Tie::Array;

sub assign_argument { $_[0] = 'updated' }

my @source = ('first', 'second', 'third');
my @indices = (1);
sub change_source_then_choose {
    shift @source;
    return \&assign_argument;
}
change_source_then_choose()->(@source[@indices]);
is_deeply(\@source, ['updated', 'third'], 'a staged slice aliases its original element after a shift');

my @sparse = ('first');
sub extend_source_then_choose {
    is(scalar @sparse, 4, 'the sparse slot exists before selecting the coderef');
    return \&assign_argument;
}
@indices = (3);
extend_source_then_choose()->(@sparse[@indices]);
is_deeply(\@sparse, ['first', undef, undef, 'updated'], 'a staged sparse slot remains writable');

my @tied;
tie @tied, 'Tie::StdArray';
@tied = ('first', 'second');
sub choose_assignment { return \&assign_argument }
@indices = (1);
choose_assignment()->(@tied[@indices]);
is_deeply(\@tied, ['first', 'updated'], 'a staged tied slot preserves FETCH and STORE');

done_testing();
