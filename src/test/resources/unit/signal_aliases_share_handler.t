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
plan tests => 3;

my @received;
my $handler = sub { push @received, $_[0] };
{
    local $SIG{$alias_name} = $handler;
    is($SIG{$canonical_name}, $handler,
        "$alias_name and $canonical_name refer to one signal handler");
    kill $alias_name, $$;
    kill $canonical_name, $$;
    is_deeply(\@received, [$canonical_name, $canonical_name],
        'kill accepts the alias and canonical signal names');
}
ok(!defined $SIG{$alias_name} && !defined $SIG{$canonical_name},
    'local signal alias restores the shared handler slot');
