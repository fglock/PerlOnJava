use strict;
use warnings;
use Test::More tests => 3;

use Pod::Functions;

is($Pod::Functions::Type{print}, 'I/O', 'print has its core function category');
is($Pod::Functions::Type{open}, 'File', 'open has its core function category');
ok(exists $Pod::Functions::Type{map}, 'function metadata includes map');
