use strict;
use warnings;
use B ();
use Scalar::Util qw(refaddr);
use Test::More;
use feature 'refaliasing';
no warnings 'experimental::refaliasing';

my @values = (11, 12, 13, 14);
my $cell = \$values[0];
my $baseline = B::svref_2object($cell)->REFCNT;
\$values[1] = $cell;
\$values[3] = $cell;
is(B::svref_2object($cell)->REFCNT, $baseline + 2, 'two aliased slots increase the count');
splice @values, 2, 1;
is(B::svref_2object($cell)->REFCNT, $baseline + 2, 'splicing out an unrelated slot preserves the count');
splice @values, 1, 1, 23, 24;
is(B::svref_2object($cell)->REFCNT, $baseline + 1, 'replacing an aliased slot removes one owner');
shift @values;
is(B::svref_2object($cell)->REFCNT, $baseline, 'shifting out an alias preserves the remaining one');
is(refaddr(\$values[-1]), refaddr($cell), 'the remaining alias retains the scalar identity');
$#values = 0;
is(B::svref_2object($cell)->REFCNT, $baseline - 1, 'array truncation releases the last array slot');

my @second;
\(@second) = ($cell, $cell, $cell);
is(B::svref_2object($cell)->REFCNT, $baseline + 2, 'a whole array refalias assignment counts every slot');
\(@second) = ($cell, $cell);
is(B::svref_2object($cell)->REFCNT, $baseline + 1, 'replacing an entire alias list updates its count');
my @third;
\(@third) = ($cell, $cell);
is(B::svref_2object($cell)->REFCNT, $baseline + 3, 'two arrays contribute their respective slot counts');
@second = (31);
is(B::svref_2object($cell)->REFCNT, $baseline + 1, 'clearing one array does not drop the other array aliases');
@third = (41);
is(B::svref_2object($cell)->REFCNT, $baseline - 1, 'clearing both arrays releases every array slot');

done_testing;
