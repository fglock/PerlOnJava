use strict;
use warnings;
use B ();
use Test::More tests => 2;

{
    package ForwardDeclarationBase;
    sub agent;

    package ForwardDeclarationChild;
    our @ISA = ('ForwardDeclarationBase');
    sub agent { return 'implemented' }
}

my $forward = B::svref_2object(\*ForwardDeclarationBase::agent)->CV;
is(B::class($forward->START), 'NULL',
    'an abstract forward declaration has no CV start');

my $implemented = B::svref_2object(\*ForwardDeclarationChild::agent)->CV;
isnt(B::class($implemented->START), 'NULL',
    'a concrete implementation has a CV start');
