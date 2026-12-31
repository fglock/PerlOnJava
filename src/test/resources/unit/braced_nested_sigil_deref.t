use strict;
use warnings;
use Test::More;

my $x = [[{ a => 1, b => 2 }]];
my @k = sort keys %{ @{$x->[0]}[0] };
is_deeply(\@k, ['a', 'b'], 'keys %{ @{$expr}[0] } parses as braced hash dereference');

my $y = { arr => [10, 20] };
my @elems = @{ %{$y}{arr} };
is_deeply(\@elems, [10, 20], '@{ %{$expr}{key} } parses as braced array dereference');

my $h = { outer => { inner => 99 } };
my @hk = keys %{ %{$h}{outer} };
is_deeply(\@hk, ['inner'], 'keys %{ %{$expr}{key} } parses as braced hash dereference');

my $s = "ok";
my $sr = [\$s];
is(${ @{$sr}[0] }, 'ok', '${ @{$expr}[0] } parses as braced scalar dereference');

{
    no strict 'vars';
    local %@ = (err => 1);
    my @punct = keys %{ @ };
    is_deeply(\@punct, ['err'], 'bare %{ @ } still refers to punctuation hash %@');
}

done_testing();
