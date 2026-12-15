use strict;
use warnings;
use Test::More;
BEGIN { eval { require PPI; 1 } or plan skip_all => 'PPI is not installed' }
my $source = 'my $x = 1;';
my $doc = PPI::Document->new(\$source);
ok($doc, 'tokenizer parses a basic declaration') or diag PPI::Document->errstr;
done_testing;
