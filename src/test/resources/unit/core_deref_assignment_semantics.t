use strict;
use warnings;
use Test::More;

my @array = (66, 77, 'abc', { foo => [ 'def', { c => 15 } ] });
my $array_ref = \@array;
my ($array_index, $hash_key, $nested_index, $nested_key, $zero) =
    (3, 'foo', 1, 'c', 0);

{
    is(
        local+($array_ref // 0)->[$array_index]{$hash_key}
            [$nested_index + $zero]{$nested_key} = 25,
        25,
        'local+ localizes a chained dereference expression',
    );
    is(
        ($array_ref // 0)->[$array_index]{$hash_key}
            [$nested_index + $zero]{$nested_key},
        25,
        'localized chained dereference is visible in scope',
    );
}
is(
    ($array_ref // 0)->[$array_index]{$hash_key}
        [$nested_index + $zero]{$nested_key},
    15,
    'local+ restores the original chained dereference value',
);

my @values = ('first', 'second');
my @references = (\@values);
is($references[0]->@[0], 'first',
    'postfix array dereference indexes an expression result');

is([1 .. 10]->$#*, 9,
    'postfix array last-index dereference reads an expression result');
my @last_index_target = (1 .. 10);
(\@last_index_target)->$#*--;
is_deeply(\@last_index_target, [1 .. 9],
    'postfix array last-index dereference remains an lvalue');

{
    no strict qw(refs vars);
    our $rt131627 = 1;
    my @symbolic = (10 .. 12);
    is($symbolic[qw(rt131627)->$*], 11,
        'postfix scalar dereference accepts a list expression');
}

done_testing();
