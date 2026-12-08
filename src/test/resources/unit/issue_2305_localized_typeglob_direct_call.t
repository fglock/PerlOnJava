use strict;
use warnings;
use Test::More;

our $captured;

sub append_attr {
    die 'the original append_attr was called';
}

sub invoke_attr (&) {
    my $callback = shift;
    my @args = $callback->();
    append_attr(@args);
}

sub render_tag (&) {
    my $callback = shift;
    no warnings 'redefine';
    local *append_attr = sub { $captured = join '=', @_ };
    $callback->();
}

render_tag { invoke_attr { src => 'cat.gif' } };

is($captured, 'src=cat.gif', 'direct calls see a dynamically localized typeglob');

done_testing;
