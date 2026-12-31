use strict;
use warnings;
use Test::More;

# 1. Void-context postfix ++ on a read-only foreach alias must die.
my @a = (1, 2);
my $ok = eval {
    for my $v (@a, 3, 4) {
        $v++;
    }
    1;
};
ok(!$ok, "void-context \$v++ on read-only foreach alias dies");
like($@, qr/Modification of a read-only value attempted/, "error message matches Perl");
is_deeply(\@a, [2, 3], "mutable elements before read-only literal were incremented");

# 2. Passing a hash to a subroutine aliases its values in @_.
my %h = (aa => 123);
sub inc_second { $_[1]++ }
inc_second(%h);
is($h{aa}, 124, "modifying \$_[1] aliases and updates hash value");

# Modifying the key in @_ does not rename the key in %h.
sub inc_first { $_[0]++ }
inc_first(%h);
ok(exists $h{aa} && !exists $h{ab}, "modifying hash key in \@_ does not rename hash key");

done_testing();
