use strict;
use warnings;
use Test::More tests => 1;

{
    package Issue2567::Stream;
    sub sort_with_caller_alias {
        my ($comparator, @items) = @_;
        my $pkg = caller;
        {
            no strict 'refs';
            local *{ $pkg . '::a' } = *{ __PACKAGE__ . '::a' };
            local *{ $pkg . '::b' } = *{ __PACKAGE__ . '::b' };
            @items = sort $comparator @items;
        }
        return @items;
    }
}

my @sorted = Issue2567::Stream::sort_with_caller_alias(sub { $a <=> $b }, 3, 1, 2);
is_deeply(\@sorted, [1, 2, 3], 'sort comparator sees localized aliased $a and $b globals');
