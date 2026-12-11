use strict;
use warnings;
use Test::More;
use Scalar::Util qw(blessed);

package StashFirstPlain;
our $plain_decl = __PACKAGE__;

package main::StashFirstPlain;
our $root_existing_decl = __PACKAGE__;

sub StashFirstBySub::marker { 1 }
package main::StashFirstBySub;
our $root_sub_decl = __PACKAGE__;

package main;
my $existing_stash = \%main::StashFirstByVariable::;
package main::StashFirstByVariable;
our $root_variable_decl = __PACKAGE__;

package main::StashFirstFresh;
sub marker { 1 }
our $fresh_decl = __PACKAGE__;

package main;
is($StashFirstPlain::plain_decl, 'StashFirstPlain',
    'plain declaration records the plain stash name');
is($StashFirstPlain::root_existing_decl, 'StashFirstPlain',
    'root-qualified declaration reuses a stash created by a plain declaration');
is($StashFirstBySub::root_sub_decl, 'StashFirstBySub',
    'root-qualified declaration reuses a stash created by a sub');
is($StashFirstByVariable::root_variable_decl, 'main::StashFirstByVariable',
    'root-qualified declaration keeps the name for a stash created by a variable reference');

my $plain_bless = bless {}, 'main::StashFirstPlain';
is(ref($plain_bless), 'StashFirstPlain', 'ref uses the first stash name');
is(blessed($plain_bless), 'StashFirstPlain', 'blessed uses the first stash name');
like("$plain_bless", qr/^StashFirstPlain=HASH\(/,
    'reference stringification uses the first stash name');

my $fresh = bless {}, 'StashFirstFresh';
is($StashFirstFresh::fresh_decl, 'main::StashFirstFresh',
    'new root-qualified declaration keeps its root spelling');
is(ref($fresh), 'main::StashFirstFresh', 'ref keeps the new stash spelling');
is(blessed($fresh), 'main::StashFirstFresh', 'blessed keeps the new stash spelling');
like("$fresh", qr/^main::StashFirstFresh=HASH\(/,
    'reference stringification keeps the new stash spelling');
ok($fresh->isa('StashFirstFresh'), 'method dispatch uses the canonical stash');
is($fresh->marker, 1, 'methods remain available through the canonical stash');

done_testing();
