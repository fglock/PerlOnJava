use strict;
use warnings;
use Data::Dumper;
use Test::More;

local $Data::Dumper::Indent = 0;
local $Data::Dumper::Terse = 1;

my $regex = qr/\x{8b80}/;
my ($pattern, $flags) = re::regexp_pattern($regex);
is($pattern, '\x{8b80}', 'regexp_pattern preserves the Unicode escape');
is($flags, 'u', 'regexp_pattern reports implicit Unicode matching');
is(Data::Dumper->new([[$regex]])->Dumpxs, '[qr/\x{8b80}/u]',
    'Data::Dumper emits the implicit Unicode modifier');

done_testing;
