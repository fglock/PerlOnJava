use strict;
use warnings;
use Test::More;

# Modifying operators applied to a substr lvalue act on the substring and
# store the result back into the parent string.

{
    my $x = "abcdef";
    substr($x, 0, 1) .= "Z";
    is($x, "aZbcdef", '.= on substr');
    substr($x, 1, 1) =~ s/Z/!/;
    is($x, "a!bcdef", 's/// on substr');
    substr($x, 2, 1) =~ tr/b/B/;
    is($x, "a!Bcdef", 'tr on substr');
    substr($x, 0, 2) x= 2;
    is($x, "a!a!Bcdef", 'x= on substr');
}

{
    my $y = "a9";
    substr($y, 1, 1) += 1;
    is($y, "a10", '+= on substr');
    $y = "a9";
    substr($y, 1, 1)++;
    is($y, "a10", 'postfix ++ on substr');
    $y = "abc9";
    my $old = substr($y, 3, 1)++;
    is($y, "abc10", 'postfix ++ stores into the parent');
    is($old, "9", 'postfix ++ returns the old substring');
    $y = "ab10";
    --substr($y, 2, 2);
    is($y, "ab9", 'prefix -- on substr');
    $y = "az";
    ++substr($y, 1, 1);
    is($y, "aaa", 'magic string increment on substr');
}

{
    use integer;
    my $y = "x5";
    substr($y, 1, 1)++;
    is($y, "x6", '++ on substr under use integer');
}

{
    my $y = "a9";
    my $r = \substr($y, 1, 1);
    $$r++;
    is($y, "a10", '++ through a substr reference');
    $y = "a9";
    $r = \substr($y, 1, 1);
    $$r .= "Z";
    is($y, "a9Z", '.= through a substr reference');
}

{
    my $y = "abcdef";
    my $removed = chop(substr($y, 0, 3));
    is($y, "abdef", 'chop on substr');
    is($removed, "c", 'chop on substr returns the removed character');
    $y = "ab\ncd";
    my $count = chomp(substr($y, 0, 3));
    is($y, "abcd", 'chomp on substr');
    is($count, 1, 'chomp on substr returns the count');
}

done_testing;
