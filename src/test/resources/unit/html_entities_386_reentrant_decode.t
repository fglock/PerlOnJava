use strict;
use warnings;
use Test::More;
use HTML::Entities qw(_decode_entities);

my %entities;
$entities{foo} = '';
$entities{bar} = '&foo;X&bar;';
_decode_entities($entities{bar}, \%entities);
is($entities{bar}, 'X&foo;X&bar;', 'self-reference expands from its call-entry value');

{
    package HTML386MutateOnFetch;
    require Tie::Hash;
    our @ISA = ('Tie::StdHash');
    our $target;
    sub FETCH { undef $$target; 'x' }
}

my %tied;
tie %tied, 'HTML386MutateOnFetch';
my $input = '&foo;' . ('a' x 40);
$HTML386MutateOnFetch::target = \$input;
my $error = eval { _decode_entities($input, \%tied); '' } || $@;
like($error, qr/modified while fetching an entity value/,
    'tied lookup cannot mutate the decoded input');

done_testing;
