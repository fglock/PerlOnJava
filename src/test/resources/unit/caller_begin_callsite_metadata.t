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

BEGIN {
    require File::Temp;
    my ($module_fh, $module_path) = File::Temp::tempfile(SUFFIX => '.pm');
    print {$module_fh} <<'MODULE';
package CallerBeginCallsiteMetadata::Nested;
use Carp qw/confess/;
sub fail { confess 'expected failure' }
1;
MODULE
    close $module_fh or die "close $module_path: $!";
    require $module_path;
    unlink $module_path or die "unlink $module_path: $!";
}

ok(CallerBeginCallsiteMetadata::Nested->can('confess'),
    'nested require keeps its own caller package while BEGIN is active');

done_testing;
