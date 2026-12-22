use strict;
use warnings;
use Data::Dumper;
use Test::More;

local $Data::Dumper::Indent = 0;
local $Data::Dumper::Terse = 1;
local $Data::Dumper::Useqq = 1;

my @versions = (v65.66.67, v65.66.067, v65.66.6_7);
is(Data::Dumper->new([\@versions])->Dumpxs,
    '[v65.66.67,v65.66.067,v65.66.6_7]',
    'vstring dumping preserves component spelling');

no strict 'refs';
my $name = 'L' . chr(233) . 'on';
my @glob_and_ref = map { $_, \$_ } *{$name};
is(Data::Dumper->new([\@glob_and_ref], ['globs'])->Dumpxs,
    '[*{"::L\\351on"},\\*{"::L\\351on"}]',
    'Unicode typeglob names use Perl byte escaping');

done_testing;
