use strict;
use warnings;
use Test::More;

our @attribute_names;
{
    package main::attribute_handlers_multi;
    use Attribute::Handlers;

    sub M :ATTR(CODE,RAWDATA) {
        my ($package, $symbol) = @_;
        push @main::attribute_names, *{$symbol}{NAME};
    }

    sub first :M { 1 }
}

is_deeply(\@attribute_names, ['first'],
    'attribute handler resolves a named CV before its stash entry is visible');

done_testing();
