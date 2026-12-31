use strict;
use warnings;
use Test::More;

my @foo = (0, 123);
is("${foo[1]}[2]", '123[2]', 'braced array element interpolation stops at closing brace');

my %bar = (a => 'val');
is("${bar{a}}{b}", 'val{b}', 'braced hash element interpolation stops at closing brace');

my $ref = [10, 20];
is("${$ref}[0]", '10', 'braced scalar deref consumes trailing array subscript');

my @a = ([30, 40]);
is("${$a[0]}[1]", '40', 'braced array element scalar deref consumes trailing array subscript');

my $href = { x => 'hello' };
is("${$href}{x}", 'hello', 'braced scalar deref consumes trailing hash subscript');

done_testing();
