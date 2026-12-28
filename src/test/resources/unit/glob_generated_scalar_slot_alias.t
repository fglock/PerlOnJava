use strict;
use warnings;
use Scalar::Util qw(refaddr);
use Symbol qw(gensym);
use Test::More;

my $outer = \gensym;
my $glob = $$outer;
my $inner = \$$outer;
*$$outer = $outer;
is(refaddr(*$$outer{SCALAR}), refaddr($inner), 'glob scalar slot aliases the referenced scalar cell');
is(refaddr(${*$$outer{SCALAR}}), refaddr($glob), 'glob scalar slot contains the original glob reference');
*$$outer = [qw(foo bar baz)];
*$$outer = {after => 'later'};
is(refaddr(*$$outer{SCALAR}), refaddr($inner), 'array and hash updates preserve the scalar slot alias');
is_deeply(*$$outer{ARRAY}, [qw(foo bar baz)], 'glob still owns its array');
is_deeply(*$$outer{HASH}, {after => 'later'}, 'glob still owns its hash');

my $wrapper = \$glob;
*$$outer = $wrapper;
is(refaddr(*$$outer{SCALAR}), refaddr($wrapper), 'replacing the scalar slot aliases the new cell');
is(refaddr(${*$$outer{SCALAR}}), refaddr($glob), 'replacement resolves to the same glob reference');
done_testing;
