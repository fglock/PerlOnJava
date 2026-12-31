use strict;
use warnings;
use Test::More;

# Repeated sort() over a persistent array must not accumulate transient
# container-owner entries on the array's elements (quadratic slowdown in
# op/threads.t test 4).
sub by_len_desc { length($b) <=> length($a) }

my @list = qw(
    x yy zzz a bb ccc aaaaa z hello s thisisalongname 1 2 3
    abc xyz 1234567890 m n p
);

my @last;
for my $j (1 .. 30_000) {
    for my $k (sort by_len_desc @list) {
        $last[0] = $k if $j == 30_000;
    }
}

is($last[0], 'p', 'repeated sort completes and preserves expected order')
    or diag("got $last[0]");

my @sorted = sort by_len_desc @list;
is($sorted[0], 'thisisalongname', 'longest element sorts first');
is($sorted[1], '1234567890', 'second longest element sorts second');

done_testing();
