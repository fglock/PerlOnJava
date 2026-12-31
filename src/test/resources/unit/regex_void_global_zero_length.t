use strict;
use warnings;
use Test::More;

# Void-context m/.../g must perform NOTEMPTY retry after a zero-length match,
# matching scalar-context m/.../g behavior for $1, $&, and pos().
$_ = "bar";
my @void_results;
for my $i (1..8) {
    m/(\w??)/g;
    push @void_results, [defined($1) ? $1 : "UNDEF", defined($&) ? $& : "UNDEF", pos() // "UNDEF"];
}

is_deeply(\@void_results, [
    ["", "", 0],
    ["b", "b", 1],
    ["", "", 1],
    ["a", "a", 2],
    ["", "", 2],
    ["r", "r", 3],
    ["", "", 3],
    ["", "", "UNDEF"],
], "void-context m/(\\w??)/g performs NOTEMPTY retry and advances pos()");

# Compare directly with scalar context.
$_ = "bar";
my @scalar_results;
for my $i (1..8) {
    my $ok = m/(\w??)/g;
    push @scalar_results, [defined($1) ? $1 : "UNDEF", defined($&) ? $& : "UNDEF", pos() // "UNDEF"];
}
is_deeply(\@void_results, \@scalar_results, "void context matches scalar context");

done_testing();
