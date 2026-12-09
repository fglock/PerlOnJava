use strict;
use warnings;
use Test::More tests => 1;

my @states;
while (<DATA>) {
    chomp;
    my $in_header = /^## name/ .. /^## cut/;
    push @states, defined($in_header) ? "$in_header" : '';
}

is_deeply(\@states, ['', '1', '2', '3E0', '', '1', '2', '3E0'],
    'regex endpoints start and stop the scalar flip-flop on matching lines');

__DATA__
## - Perl::Critic::Policy::Example [ 1.0 ] -
## name First section
## failures 0
## cut
## - Perl::Critic::Policy::Example [ 1.1 ] -
## name Second section
## failures 0
## cut
