use strict;
use warnings;
use Test::More tests => 6;

our (@format_contexts, @value_contexts);

sub format_string {
    push @format_contexts, defined(wantarray)
        ? wantarray ? 'list' : 'scalar'
        : 'void';
    return '%s %s';
}

sub format_values {
    push @value_contexts, defined(wantarray)
        ? wantarray ? 'list' : 'scalar'
        : 'void';
    return ('red', 'blue');
}

my @ordinary = (sprintf(format_string(), format_values()), 'tail');
is($format_contexts[-1], 'scalar',
    'sprintf evaluates the ordinary format subroutine in scalar context');
is($value_contexts[-1], 'list',
    'sprintf evaluates the formatting values in list context');
is_deeply(\@ordinary, ['red blue', 'tail'],
    'all values from a list-producing formatter argument are passed through');

{
    use bytes;
    my @byte_values = (sprintf(format_string(), format_values()), 'tail');
    is($format_contexts[-1], 'scalar',
        'use bytes keeps the format subroutine in scalar context');
    is($value_contexts[-1], 'list',
        'use bytes keeps formatting values in list context');
    is_deeply(\@byte_values, ['red blue', 'tail'],
        'use bytes passes all list-producing formatting values through');
}
