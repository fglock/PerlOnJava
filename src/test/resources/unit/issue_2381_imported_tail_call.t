use strict;
use warnings;
use Test::More tests => 4;

{
    package LocalImportedTail;
    use Scalar::Util qw(blessed);
    sub ordinary { return blessed($_[0]); }
    sub tail { goto &blessed; }
    BEGIN { delete $LocalImportedTail::{blessed}; }
}

my $object = bless {}, 'LocalTailObject';
ok(!exists $LocalImportedTail::{blessed}, 'namespace cleanup removes the imported glob');
is(LocalImportedTail::ordinary($object), 'LocalTailObject',
    'an ordinary compiled call retains the imported CV');
my $result = eval { LocalImportedTail::tail($object) };
is($@, '', 'named tailcall survives the cleanup');
is($result, 'LocalTailObject', 'tailcall passes its original arguments to the retained CV');
