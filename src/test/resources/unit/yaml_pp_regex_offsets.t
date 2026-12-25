use strict;
use warnings;
use Test::More tests => 3;
use YAML::PP;

my $yaml = YAML::PP->new(schema => [qw(Core Perl)]);
my $input = 'bug';
$input =~ /(b)(a)?(ug)/;

# Pass the actual match arrays so the serializer reads the live offsets.
my $end = $yaml->load_string($yaml->dump_string(\@+));
my $start = $yaml->load_string($yaml->dump_string(\@-));
is_deeply($end, [3, 1, undef, 3], 'end offsets keep their values and unmatched entries');
is_deeply($start, [0, 0, undef, 1], 'start offsets keep their values and unmatched entries');
is_deeply($yaml->load_string($yaml->dump_string([3, 1, undef, 3])),
    [3, 1, undef, 3], 'ordinary scalars still round trip');
