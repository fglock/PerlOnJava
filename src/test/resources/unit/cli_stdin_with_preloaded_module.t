use strict;
use warnings;
use File::Spec;
use File::Temp qw(tempdir);
use Test::More;

my $directory = tempdir(CLEANUP => 1);
my $module_path = File::Spec->catfile($directory, 'LocalStdinCapture.pm');
open my $module, '>', $module_path or die "open module: $!";
print {$module} <<'MODULE';
package LocalStdinCapture;
sub import { tie *STDERR, $_[0], $_[1] or die "tie diagnostic log: $!" }
sub TIEHANDLE {
    my ($class, $path) = @_;
    open my $log, '>', $path or die "open diagnostic log: $!";
    return bless { log => $log }, $class;
}
sub PRINT {
    my $self = shift;
    print { $self->{log} } @_;
}
END { untie *STDERR }
1;
MODULE
close $module or die "close module: $!";

my @cases = (
    ['valid', 'warn "from stdin"', qr/from stdin at - line 1/, 1],
    ['invalid', 'warn \"boo\"', qr/Can't find string terminator .* at - line 1/, 0],
);
for my $case (@cases) {
    my ($label, $source, $expected, $expected_success) = @$case;
    my $log_path = File::Spec->catfile($directory, "$label.log");
    open my $input, '|-', $^X, "-I$directory", "-MLocalStdinCapture=$log_path"
        or die "start interpreter: $!";
    print {$input} $source or die "write interpreter source: $!";
    is(close($input) ? 1 : 0, $expected_success, "$label stdin program exits as expected");
    open my $log, '<', $log_path or die "read diagnostic log: $!";
    my $diagnostics = do { local $/; <$log> };
    like($diagnostics, $expected, "$label stdin diagnostic reaches preloaded tied STDERR");
}

done_testing;
