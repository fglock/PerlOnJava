use strict;
use warnings;
use Test::More;
use Data::Dumper;
use Scalar::Util qw(refaddr);

# Distinct live scalars must report distinct addresses. A 31-bit identity
# hash collides in graphs of this size, which Data::Dumper with Purity
# reports as an alias ("${\$VAR1->...}") of an unrelated scalar.
my $n = 200_000;
my @cells;
for my $i (1 .. $n) {
    my $v = "v$i";
    push @cells, \$v;
}
my %seen;
my $dups = 0;
for my $r (@cells) {
    $dups++ if $seen{ refaddr($r) }++;
}
is($dups, 0, 'refaddr of distinct live scalars is unique');

{
    local $Data::Dumper::Purity = 1;
    local $Data::Dumper::Indent = 0;
    local $Data::Dumper::Sortkeys = 1;
    my %h;
    $h{ sprintf '%06d', $_ } = { SUBSYSTEM => 'msr', size => $_ } for 1 .. 5_000;
    my $out = Dumper(\%h);
    unlike($out, qr/\$\{\\/, 'Purity dump of distinct scalars has no alias references');
}

{
    my @refs = (\my $s, [], {}, sub { 1 });
    my @bad = grep { refaddr($_) <= 0 || "$_" !~ /\(0x[0-9a-f]+\)$/ } @refs;
    is(scalar(@bad), 0, 'addresses are positive and stringify as hex');
}

done_testing;
