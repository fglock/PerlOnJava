use strict;
use warnings;
use Test::More;

package CallerBeginCallsiteMetadata::Helper;
sub location { [caller(0)] }
sub imported_location { $main::IMPORTED_PACKAGE = scalar caller(0) }

package Test2::Tools::Defer;
sub def { $main::DEFERRED_PACKAGE = scalar caller(0) }

package main;
our $IMPORTED_PACKAGE;
our $DEFERRED_PACKAGE;
our @CALLER;
my $expected_line = __LINE__ + 1;
BEGIN { @CALLER = @{CallerBeginCallsiteMetadata::Helper::location()} }

is($CALLER[0], 'main', 'caller in BEGIN reports the call-site package');
is($CALLER[2], $expected_line, 'caller in BEGIN reports the call-site line');
like($CALLER[1], qr/caller_begin_callsite_metadata\.t\z/,
    'caller in BEGIN reports the call-site file');

BEGIN {
    *main::imported_location = \&CallerBeginCallsiteMetadata::Helper::imported_location;
    imported_location();
}
is($IMPORTED_PACKAGE, 'main',
    'caller in BEGIN reports the package calling an imported sub');

BEGIN {
    *main::def = \&Test2::Tools::Defer::def;
    def();
}
is($DEFERRED_PACKAGE, 'main',
    'Test2::Tools::Defer-style def records the BEGIN caller package');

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
