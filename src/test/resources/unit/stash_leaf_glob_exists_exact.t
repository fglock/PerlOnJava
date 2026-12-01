use strict;
use warnings;
use Test::More;

# Stash element lookups for leaf glob names match exactly, while package
# entries ("Name::") match any symbol below that package.

{
    no strict 'refs';
    ${"StashLeaf::scalar_only"} = 1;
    @{"StashLeaf::array_only"} = (1);
    %{"StashLeaf::hash_only"} = (a => 1);
    *{"StashLeaf::code_only"} = sub { 42 };
    *{"StashLeaf::alias"} = \&{"StashLeaf::code_only"};
    ${"StashLeaf::Deep::Inner::value"} = 1;
}
sub StashLeaf::declared_only;
open(StashLeaf::FH, '<', $0) or die "open: $!";

for my $name (qw(scalar_only array_only hash_only code_only alias declared_only FH)) {
    ok exists $StashLeaf::{$name}, "exists for $name";
    ok defined $StashLeaf::{$name}, "defined glob for $name";
}

for my $name (qw(scalar_onl scalar_only_ code array hash_ FHX alia declared)) {
    ok !exists $StashLeaf::{$name}, "no exists for near miss $name";
}

ok exists $main::{"StashLeaf::"}, 'package entry exists in main';
ok exists $StashLeaf::{"Deep::"}, 'nested package entry exists';
ok exists $StashLeaf::Deep::{"Inner::"}, 'doubly nested package entry exists';
ok !exists $StashLeaf::{"Dee::"}, 'partial package name does not exist';
ok !exists $main::{"StashLea::"}, 'partial top-level package name does not exist';

is StashLeaf::alias(), 42, 'alias calls the aliased code';
close StashLeaf::FH;

done_testing;
