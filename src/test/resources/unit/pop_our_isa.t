use strict;
use warnings;
use Test::More;

{
    package Test::PopOurISA;
    BEGIN { @Test::PopOurISA::ISA = ('Test::Parent') }
    no warnings 'misc';
    our $popped = pop our @ISA;
}

is($Test::PopOurISA::popped, 'Test::Parent', 'pop accepts an our-declared array');
is_deeply(\@Test::PopOurISA::ISA, [], 'pop updates the declared array');

done_testing();
