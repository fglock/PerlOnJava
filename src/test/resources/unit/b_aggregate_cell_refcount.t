use strict;
use warnings;
use B ();
use Scalar::Util qw(isweak refaddr weaken);
use Test::More;

my @items = ('first', 'second');
my $array_cell = B::svref_2object(\$items[0]);
is($array_cell->REFCNT, 1, 'an array element starts with one storage owner');

my $readref = \$items[0];
is($array_cell->REFCNT, 2, 'a lexical scalar reference adds a strong owner');
my %links = (first => $readref);
is(refaddr($links{first}), refaddr(\$items[0]), 'the hash reference reaches the original array cell');
is($array_cell->REFCNT, 3, 'a hash value adds a distinct strong owner');

my $weak = $links{first};
is($array_cell->REFCNT, 4, 'a copied reference initially adds an owner');
weaken($weak);
ok(isweak($weak), 'the copied reference is weak after weakening');
is($array_cell->REFCNT, 3, 'weak references do not contribute to the strong count');

delete $links{first};
is($array_cell->REFCNT, 2, 'removing the hash reference removes just its owner');
undef $readref;
is($array_cell->REFCNT, 1, 'dropping the lexical reference leaves only array storage');
{
    my $scoped = \$items[0];
    is($array_cell->REFCNT, 2, 'entering a lexical scope can add an owner');
}
is($array_cell->REFCNT, 1, 'leaving the scope removes that lexical owner');

my %values = (before => 'key value');
my $hash_cell = B::svref_2object(\$values{before});
my $saved = \$values{before};
is($hash_cell->REFCNT, 2, 'a hash cell and its lexical reference are counted separately');
my @copies = ($saved);
is($hash_cell->REFCNT, 3, 'an array can own another reference to that hash cell');
delete $values{before};
is($hash_cell->REFCNT, 2, 'removing the original slot leaves two owners');
is(refaddr($copies[0]), refaddr($saved), 'the removed hash cell is still shared');
undef $saved;
is($hash_cell->REFCNT, 1, 'dropping one alias still leaves the array reference');

done_testing;
