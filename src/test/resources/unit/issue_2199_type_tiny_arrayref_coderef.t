use strict;
use warnings;
use Test::More;

if (!eval {
    require Type::Tiny;
    require Types::Standard;
    Types::Standard->import(qw(ArrayRef InstanceOf));
    1;
}) {
    plan skip_all => 'Type::Tiny and Types::Standard are not installed';
}

{
    package Local::Item;
    sub new { bless {}, shift }
}

my $type = eval q{ ArrayRef[InstanceOf['Local::Item']] };
die $@ if $@;
my $coderef = \&$type;

is(ref($type), 'Type::Tiny', 'parameterized ArrayRef is a Type::Tiny constraint');
is(ref($coderef), 'CODE', 'parameterized ArrayRef converts to a coderef');
ok(eval { $coderef->([Local::Item->new]); 1 }, 'coderef accepts an array of matching items');
ok(!eval { $coderef->([{}]); 1 }, 'coderef rejects an array with a nonmatching item');

done_testing;
