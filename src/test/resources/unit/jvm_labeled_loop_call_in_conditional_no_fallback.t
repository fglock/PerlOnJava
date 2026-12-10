use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);
use File::Spec;

# A labeled loop inside an `if` whose condition has `or`/`and` and calls a
# subroutine (so the call site gets a control-flow dispatcher) must compile on the JVM backend. The child process runs with the
# interpreter fallback disabled, so a compilation failure is fatal.
# Standard Perl ignores the variable.
local $ENV{JPERL_DISABLE_INTERPRETER_FALLBACK} = 1;

my $program = <<'P';
our ($ch, $self);
sub idx { 0 }
sub scan {
    if ($ch eq '"' or ($self->{PROPS}[idx()] and $ch eq "'")) {
        OUTER: while (defined($ch = $self->next_chr())) {
            last OUTER if $ch eq 'z';
        }
    }
    return $ch;
}
{
    package Reader;
    sub new { my ($class, @chars) = @_; bless { chars => [@chars], PROPS => [1, 1] }, $class }
    sub next_chr { shift @{ $_[0]{chars} } }
}
no warnings;
($self, $ch) = (Reader->new(qw(a b z c)), '"');
print "1:", scan(), "\n";
($self, $ch) = (Reader->new(qw(a b)), "'");
print "2:", (defined scan() ? 'defined' : 'undef'), "\n";
($self, $ch) = (Reader->new(qw(a)), 'x');
print "3:", scan(), "\n";
P

my $dir = tempdir(CLEANUP => 1);
my $file = File::Spec->catfile($dir, 'labeled_loop_call.pl');
open my $fh, '>', $file or die "$file: $!";
print $fh $program;
close $fh;

my $out = `"$^X" "$file" 2>&1`;
is($? >> 8, 0, 'program compiles and exits cleanly') or diag $out;
is($out, "1:z\n2:undef\n3:x\n", 'labeled last, exhausted input and skipped loop');

done_testing;
