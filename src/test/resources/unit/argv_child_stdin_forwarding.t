use strict;
use warnings;
use Test::More tests => 2;
close STDIN or die "close STDIN: $!";
my $status = system($^X, '-e', 'exit(defined scalar <STDIN> ? 1 : 0)');
is($status >> 8, 0, 'child receives EOF from closed Perl STDIN');
ok($status != -1, 'closed-STDIN child launches successfully');
