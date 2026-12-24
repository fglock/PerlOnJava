use strict;
use warnings;
use threads;
use Symbol ();
use Test::More tests => 6;

{
    package LocalDeletedPackage;
    sub target { return 'original' }
    sub CLONE {
        Symbol::delete_package(__PACKAGE__);
        Symbol::delete_package('Storable');
    }
}

my $child = threads->create(sub {
    my $completed = eval { LocalDeletedPackage::target(); 1 };
    return [$completed, $@];
});
my ($completed, $error) = @{$child->join};
ok(!defined $completed, 'calling a deleted package sub aborts the eval');
like($error, qr/^Undefined subroutine &LocalDeletedPackage::target called/,
    'deleted package disables an already-compiled named call in the child');
require Storable;
my $storable_child = threads->create(sub {
    eval { Storable::freeze([]); };
    return $@;
});
like($storable_child->join, qr/^Undefined subroutine &Storable::freeze called/,
    'a compiled call to a deleted module also becomes undefined');
ok(defined &Storable::freeze, 'deleting the module in a child leaves it defined in the parent');
is(LocalDeletedPackage::target(), 'original', 'child package deletion leaves parent binding alone');
my $captured = \&LocalDeletedPackage::target;
Symbol::delete_package('LocalDeletedPackage');
is($captured->(), 'original', 'an independently captured body survives removing its glob');
