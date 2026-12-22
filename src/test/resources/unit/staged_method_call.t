use strict;
use warnings;
use Test::More;

{
    package StagedMethodA;
    sub get { $_[0]->{value} }
    sub add { $_[0]->{value} + $_[1] }
    sub rename { $_[0] = 'replaced'; return 1 }
    sub context { return wantarray ? 'list' : defined(wantarray) ? 'scalar' : 'void' }
}
{
    package StagedMethodB;
    sub get { $_[0]->{value} + 10 }
}

my $object = bless { value => 5 }, 'StagedMethodA';
is($object->get(), 5, 'method reads invocant');
is($object->get(), 5, 'cached method reads invocant');
my $amount = 3;
is($object->add($amount), 8, 'method reads an explicit argument');
is($object->add($amount), 8, 'cached method reads an explicit argument');
is(scalar $object->context(), 'scalar', 'scalar context reaches method');
my @context = $object->context();
is($context[0], 'list', 'list context reaches method');
my $alias = $object;
$alias->rename();
is($alias, 'replaced', 'method argument aliases the invocant cell');
bless $object, 'StagedMethodB';
is($object->get(), 15, 'reblessing changes cached method resolution');

done_testing();
