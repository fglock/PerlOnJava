use strict;
use warnings;
use Test::More tests => 2;

sub map_outer_arguments {
    return map {
        my $before = join ',', @_;
        shift @_;
        "$before => " . join(',', @_);
    } 1 .. 2;
}

my @result = map_outer_arguments(qw(alpha beta gamma));
is_deeply(\@result,
    ['alpha,beta,gamma => beta,gamma', 'beta,gamma => gamma'],
    'map block sees and mutates the surrounding subroutine argument frame');

is_deeply([map { $_[0] } 1 .. 2], [undef, undef],
    'a top-level map block keeps its ordinary empty argument list');
