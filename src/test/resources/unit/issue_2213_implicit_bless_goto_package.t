use strict;
use warnings;
use Test::More;

package Issue2213::BlessWrapper;
our $bless = sub { goto &CORE::bless };

package main;
my $object = do { package Issue2213::Caller; []->$Issue2213::BlessWrapper::bless };
is(ref($object), 'Issue2213::Caller', 'implicit bless uses caller package through goto');

done_testing;
