use strict;
use warnings;
use Test::More;

package Issue2465Parent;
sub inherited { 'inherited' }

package main;
my $name = 'Issue2465::Confs::100000f_1cf569d2_100000f_1cf569d3';
my $parent = 'Issue2465Parent';
eval qq{\@${name}::ISA = '$parent'};
is($@, '', 'runtime eval accepts numeric-leading package segments') or diag $@;
my $object = bless {}, $name;
is($object->inherited, 'inherited', 'inherited method dispatch uses the assigned ISA');

done_testing;
