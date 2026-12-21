use strict;
use warnings;
use Test::More;

package CallerBeginCallsiteMetadata::Helper;
sub location { [caller(0)] }

package main;
our @CALLER;
my $expected_line = __LINE__ + 1;
BEGIN { @CALLER = @{CallerBeginCallsiteMetadata::Helper::location()} }

is($CALLER[0], 'main', 'caller in BEGIN reports the call-site package');
is($CALLER[2], $expected_line, 'caller in BEGIN reports the call-site line');
like($CALLER[1], qr/caller_begin_callsite_metadata\.t\z/,
    'caller in BEGIN reports the call-site file');

done_testing;
