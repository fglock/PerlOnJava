use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);
use File::Spec;

# A call inside an array literal is emitted inside a JVM exception range. A
# later call outside the range must not reuse the control-flow dispatcher
# emitted there. The child runs with the interpreter fallback disabled, so a
# verifier failure is fatal. Standard Perl ignores the variable.
local $ENV{JPERL_DISABLE_INTERPRETER_FALLBACK} = 1;

my $program = <<'P';
use strict;
use warnings;
use constant OUT => 1;
sub plan_tap {
    my ($plan) = @_;
    return if $plan->{none};
    if ($plan->{skip}) {
        my $reason = $plan->{details} or return [OUT, "1..0 # SKIP\n"];
        chomp($reason);
        return [OUT, '1..0 # SKIP ' . $reason . "\n"];
    }
    return [OUT, "1.." . $plan->{count} . "\n"];
}
print join('|', @{ plan_tap({ count => 3 }) }), "\n";
print join('|', @{ plan_tap({ skip => 1, details => 'why' }) }), "\n";
print join('|', @{ plan_tap({ skip => 1 }) });
P

my $dir = tempdir(CLEANUP => 1);
my $file = File::Spec->catfile($dir, 'dispatcher_range.pl');
open my $fh, '>', $file or die "$file: $!";
print $fh $program;
close $fh;

my $out = `"$^X" "$file" 2>&1`;
is($? >> 8, 0, 'program compiles and exits cleanly') or diag $out;
is($out, "1|1..3\n\n1|1..0 # SKIP why\n\n1|1..0 # SKIP\n", 'array literals containing calls');

done_testing;
