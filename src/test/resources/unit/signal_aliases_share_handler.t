use strict;
use warnings;
use Config;
use Test::More;

my @names = split ' ', $Config{sig_name} // '';
my @numbers = split ' ', $Config{sig_num} // '';
my %canonical;
my ($canonical_name, $alias_name);

for my $index (0 .. $#names) {
    my $number = $numbers[$index];
    if (exists $canonical{$number}) {
        ($canonical_name, $alias_name) = ($canonical{$number}, $names[$index]);
        last;
    }
    $canonical{$number} = $names[$index];
}

plan skip_all => 'platform has no duplicate signal names'
    unless defined $alias_name;
plan tests => 2;

my $handler = sub { };
{
    local $SIG{$alias_name} = $handler;
    is($SIG{$canonical_name}, $handler,
        "$alias_name and $canonical_name refer to one signal handler");
}
ok(!defined $SIG{$alias_name} && !defined $SIG{$canonical_name},
    'local signal alias restores the shared handler slot');
