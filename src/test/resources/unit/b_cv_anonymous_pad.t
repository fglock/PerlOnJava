use strict;
use warnings;
use B qw(main_cv svref_2object);
use Test::More;

my $main_literal = sub { 12 };
sub containing {
    return sub { 24 };
}
my $inner_literal = containing();

sub pad_literal_roots {
    my ($cv) = @_;
    my ($names, $cells) = $cv->PADLIST->ARRAY;
    my @results;
    for my $slot (0 .. $cells->MAX) {
        my $item = $cells->ARRAYelt($slot);
        next unless $item->isa('B::CV');
        my $name = $names->ARRAYelt($slot);
        push @results, [$name->PV, ${ $item->ROOT }];
    }
    return @results;
}

my $main_root = ${ svref_2object($main_literal)->ROOT };
my $inner_root = ${ svref_2object($inner_literal)->ROOT };
my @top = pad_literal_roots(main_cv());
my @nested = pad_literal_roots(svref_2object(\&containing));
is_deeply([grep { $_->[1] == $main_root } @top], [['&', $main_root]], 'main pad contains its anonymous CV');
is_deeply([grep { $_->[1] == $inner_root } @nested], [['&', $inner_root]], 'named CV pad contains its own anonymous CV');
ok(!grep($_->[1] == $inner_root, @top), 'nested CV does not appear in the main pad');
done_testing;
