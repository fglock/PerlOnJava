use strict;
use warnings;
use Data::Dumper;
use Test::More;

local $Data::Dumper::Indent = 0;
local $Data::Dumper::Terse = 1;

my @strings = ('0', '+1', '-2', '3.0');
my @integer_context = @strings;
my @number_context = @strings;

for (@integer_context) {
    my $value = sprintf '%d', $_;
}
for (@number_context) {
    my $value = sprintf '%e', $_;
}

is(Dumper(\@strings), "['0','+1','-2','3.0']",
    'numeric use of copied array values does not change original scalar flags');
is(Dumper(\@integer_context), "[0,'+1',-2,'3.0']",
    'integer-context copies retain Perl numeric flags without rewriting strings');
is(Dumper(\@number_context), "['0','+1','-2','3.0']",
    'floating-context copies retain their original string values');

is(Data::Dumper->new([[3.0, 4.0, 6.5]])->Dumpxs,
    "['3','4','6.5']",
    'floating numeric scalars dump as strings through the XS-compatible path');

my $integer_used_double = 3.0;
my $integer_value = sprintf '%d', $integer_used_double;
is(Data::Dumper->new([[$integer_used_double]])->Dumpxs,
    '[3]', 'integer use adds the integer flag to a floating numeric scalar');

done_testing;
