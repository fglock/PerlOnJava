use strict;
use warnings;
use Test::More;

{
    no strict;
    no warnings 'reserved';
    ${ x ->{s} } = 4;
    is(${$x{s}}, 4, '${ x ->{s} } with whitespace before -> autovivifies %x');
    is(join(',', keys %x), 's', 'keys %x contains s');

    ${z->{t}} = 7;
    is(${$z{t}}, 7, '${z->{t}} without whitespace before -> autovivifies %z');
}

sub get_hashref {
    my $arg = shift ->{k};
    return $arg;
}
is(get_hashref({ k => 42 }), 42, 'shift ->{k} with whitespace works');

sub braced_shift_arrow {
    return @{ shift ->{items} };
}
is_deeply([ braced_shift_arrow({ items => [1, 2, 3] }) ], [1, 2, 3], '@{ shift ->{items} } with whitespace before -> dereferences return value');

done_testing();
