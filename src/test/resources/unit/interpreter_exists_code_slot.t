use strict;
use warnings;
use Test::More tests => 4;

sub interpreter_exists_defined_slot { 1 }
ok(exists &interpreter_exists_defined_slot,
    'exists sees a defined subroutine CODE slot');

sub interpreter_exists_stub_slot;
my $stub = \&interpreter_exists_stub_slot;
ok(exists &interpreter_exists_stub_slot,
    'exists sees a declared but undefined CODE slot');
ok(!defined &interpreter_exists_stub_slot,
    'exists does not define a declared CODE slot');

{
    package Local::InterpreterExistsCopiedStub;
    *copied_stub = $stub;
}
ok(exists &Local::InterpreterExistsCopiedStub::copied_stub,
    'exists sees a copied undefined CODE slot');

done_testing;
