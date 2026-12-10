use strict;
use warnings;
use Test::More;

{
    package ExplicitStagedMethod;
    sub read { $_[0]->{base} + $_[1] }
    sub modify { $_[1] = $_[0]->{base}; return $_[1] }
    sub unused { return $_[0]->{base} }
}

sub call_read { $_[0]->read($_[1]) }
sub call_modify { $_[0]->modify($_[1]) }
sub call_unused { $_[0]->unused($_[1]) }
my $object = bless { base => 17 }, 'ExplicitStagedMethod';
my $value = 3;
is(call_read($object, $value), 20, 'method reads the explicit argument');
is(call_read($object, $value), 20, 'cached method reads the explicit argument');
is(call_modify($object, $value), 17, 'method can assign the explicit argument');
is(call_modify($object, $value), 17, 'cached method can assign the explicit argument');
is($value, 17, 'the caller argument remains aliased');
is(call_unused($object, $value), 17, 'method may leave its explicit argument unused');
is(call_unused($object, $value), 17, 'cached method may leave its explicit argument unused');

done_testing();
