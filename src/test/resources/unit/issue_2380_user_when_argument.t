use strict;
use warnings;
use Test::More;

sub when (&) { $_[0] }
sub it { join '|', $_[0], $_[1]->(), $_[2]->() }

my $result = it 'foo', when { 1 } => sub { 'callback' };
is($result, 'foo|1|callback', 'user-defined when(&) is parsed as an argument after a comma');

done_testing();
