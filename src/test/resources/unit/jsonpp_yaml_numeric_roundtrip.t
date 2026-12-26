use strict;
use warnings;
use Test::More;
use JSON::PP qw(decode_json);
use Scalar::Util qw(dualvar);
use YAML::PP;

# JSONY's upstream acceptance compares YAML dumps from JSONY and JSON::PP.
# Integer values decoded by JSON::PP must remain numeric through YAML::PP.
my $ypp = YAML::PP->new(schema => [qw(Core Perl)]);
my $decoded = decode_json('[1, -2, 3, 67]');
my $yaml = $ypp->dump($decoded);
like($yaml, qr/^---\n- 1\n- -2\n- 3\n- 67\n\z/,
    'JSON::PP integers remain plain YAML numeric scalars');
my $roundtrip = $ypp->load_string($yaml);

is_deeply($roundtrip, $decoded,
    'YAML serialization preserves integers decoded by JSON::PP');

my $dualvar_yaml = $ypp->dump([dualvar(7, 'x')]);
is($dualvar_yaml, "---\n- x\n",
    'YAML serialization preserves a dualvar string value');

done_testing;
