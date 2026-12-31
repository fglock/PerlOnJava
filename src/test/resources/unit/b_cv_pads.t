use strict;
use warnings;
use Test::More;
use B qw(svref_2object);
use PadWalker qw(closed_over);
use Scalar::Util qw(refaddr);

my $counter = 3;
my @history = (6);
my %weights = (base => 7);
my $closure = sub {
    my $local = $counter;
    return $local + $history[0] + $weights{base};
};

my $padlist = svref_2object($closure)->PADLIST;
isa_ok($padlist, 'B::PADLIST');
my ($names, $cells) = $padlist->ARRAY;
isa_ok($names, 'B::PADNAMELIST');
isa_ok($cells, 'B::AV');
my ($named, $indexed) = closed_over($closure);
is_deeply([sort keys %$named], ['$counter', '%weights', '@history'], 'capture names exclude locals');
is(ref($indexed), 'HASH', 'list context includes captured pad indices');
my %indices_for = map { refaddr($indexed->{$_}) => $_ } keys %$indexed;
for my $name (sort keys %$named) {
    my $index = $indices_for{refaddr($named->{$name})};
    is($names->ARRAYelt($index)->PV, $name, "$name has an indexed pad name");
    is(refaddr($cells->ARRAYelt($index)->object_2svref), refaddr($named->{$name}), "$name has the same live pad cell");
}
my %pad_names = map { (($_->PV // '') => 1) } $names->ARRAY;
ok($pad_names{'$local'}, 'pad includes lexicals declared by the CV');
${ $cells->ARRAYelt($indices_for{refaddr(\$counter)})->object_2svref } = 11;
is($closure->(), 24, 'mutating the indexed pad cell updates the live closure');
my $scalar_result = scalar closed_over($closure);
is_deeply([sort keys %$scalar_result], [sort keys %$named], 'scalar context still returns the named captures');

done_testing;
