use strict;
use warnings;
use Test::More tests => 3;

our %h;
{
    local(@h{qw(a b)});
    @h{qw(a b)} = (1, 2);
    is_deeply([sort keys %h], [qw(a b)],
        'localized hash slice keys exist inside the scope');
}

is_deeply([sort keys %h], [],
    'parenthesized local hash slice removes previously absent keys');
is_deeply(\%h, {}, 'hash is restored after the localized slice scope');
