use strict;
use warnings;
use Test::More tests => 3;

sub empty_frame {
    my $before = scalar @_;
    push @_, 'local';
    return ($before, scalar @_);
}

is_deeply([empty_frame()], [0, 1], 'a zero-argument call has a writable argument frame');
is_deeply([empty_frame()], [0, 1], 'a later zero-argument call has a fresh frame');

sub nested_frame {
    push @_, 'outer';
    my @inner = empty_frame();
    return [scalar @_, @inner];
}
is_deeply(nested_frame(), [1, 0, 1], 'nested zero-argument calls keep separate frames');
