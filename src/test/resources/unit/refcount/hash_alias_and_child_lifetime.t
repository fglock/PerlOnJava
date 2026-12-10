use strict;
use warnings;
use feature 'refaliasing';
no warnings 'experimental::refaliasing';
use Test::More tests => 6;

our @destroyed;
{ package HashAliasChild; sub DESTROY { push @main::destroyed, $_[0]{id} } }
my ($first, $second) = (1, 2);
my %hash = (plain => 0);
\$hash{slot} = \$first;
$hash{slot} = 3;
is($first, 3, 'first hash alias writes its source cell');
\$hash{slot} = \$second;
$hash{slot} = 4;
is($first, 3, 'rebinding stops writing the previous source cell');
is($second, 4, 'rebound hash alias writes the new source cell');
delete $hash{slot};
$second = 5;
ok(!exists $hash{slot}, 'deleting an alias removes the hash slot');
$hash{plain} = bless { id => 7 }, 'HashAliasChild';
is_deeply(\@destroyed, [], 'hash retains the child replacing a plain value');
%hash = (new => 1);
is_deeply(\@destroyed, [7], 'replacing the hash releases the child once');
