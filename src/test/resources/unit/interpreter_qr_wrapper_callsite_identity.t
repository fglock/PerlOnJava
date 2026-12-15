use strict;
use warnings;

use Scalar::Util qw(refaddr weaken);
use Test::More tests => 4;

sub make_regex {
    return qr/abcdef/;
}

my $first = make_regex();
my $second = make_regex();
isnt(refaddr($first), refaddr($second),
    'each qr evaluation creates a distinct Perl-visible wrapper');

my $strong_copy = $first;
my $weak_copy = $first;
weaken($weak_copy);
my $pattern = "$first";
undef $first;
is("$weak_copy", $pattern,
    'a strong copy keeps the first wrapper alive after its source is cleared');
is("$strong_copy", $pattern,
    'the strong copy retains the first regex pattern');
undef $second;
is("$weak_copy", $pattern,
    'releasing another evaluation does not invalidate the first wrapper');
