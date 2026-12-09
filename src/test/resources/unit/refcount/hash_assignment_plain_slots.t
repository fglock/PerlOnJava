use strict;
use warnings;
use Test::More tests => 5;

our @destroyed;
{ package HashSlotChild; sub DESTROY { push @main::destroyed, $_[0]{id} } }
my $source = 7;
my %values = (first => $source, duplicate => 1, duplicate => 2);
is($values{duplicate}, 2, 'the last duplicate key wins');
$values{first} = 8;
is($source, 7, 'hash assignment copies the source scalar');
my $slot = \$values{first};
$$slot = bless { id => 42 }, 'HashSlotChild';
is($values{first}{id}, 42, 'the stored slot remains writable through an alias');
is_deeply(\@destroyed, [], 'the hash retains the later reference value');
delete $values{first};
undef $slot;
is_deeply(\@destroyed, [42], 'the replacement reference is released once');
