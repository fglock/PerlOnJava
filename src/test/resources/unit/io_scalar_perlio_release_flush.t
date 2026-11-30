use strict;
use warnings;
use Test::More;

my $simple = '';
open(my $simple_fh, '>:scalar:perlio', \$simple) or die $!;
print {$simple_fh} 'abc' or die $!;
is($simple, '', 'scalar PerlIO buffers writes while its handle is open');
$simple_fh = undef;
is($simple, 'abc', 'dropping a simple open handle flushes its buffered data');

my $complex = '';
my $complex_fh;
open(${\$complex_fh}, '>:scalar:perlio', \$complex) or die $!;
print {$complex_fh} 'xyz' or die $!;
is($complex, '', 'complex open buffers writes while its handle is open');
$complex_fh = undef;
is($complex, 'xyz', 'dropping a complex open handle flushes its buffered data');

done_testing;
