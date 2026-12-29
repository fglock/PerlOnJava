use strict;
use warnings;
use Test::More tests => 1;

my @characters = ('[', '-', ']', 'a', 'e', 'b', 'c');
@characters = sort {
    if ($a eq '[') {
        if ($b eq ']') { return 1; } else { return -1; }
    } elsif ($b eq '[') {
        if ($b eq ']') { return -1; } else { return 1; }
    } elsif ($a eq ']') {
        return -1;
    } elsif ($b eq ']') {
        return 1;
    } elsif ($a eq '-') {
        return 1;
    } elsif ($b eq '-') {
        return -1;
    } else {
        $a cmp $b;
    }
} @characters;
is(join('', @characters), '][abce-', 'custom comparator places brackets and hyphen in Perl order');
