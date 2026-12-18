use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);
use File::Spec;

# Compilation units must stay on the JVM backend. With the interpreter
# fallback disabled, a rejected class is fatal instead of silently slower.
# Standard Perl ignores the variable.
local $ENV{JPERL_DISABLE_INTERPRETER_FALLBACK} = 1;
my $dir = tempdir(CLEANUP => 1);

my %programs = (
    'lexical declared in nested loops' => <<'P',
my $f = sub { 1 };
my $best;
for my $name (1) {
    my $r;
    for my $rep (1 .. 8) {
        my $q = 0;
        while ($q < 3) { $r = $f->(1000); $q++ }
        my $e = 3;
        $best = $e;
    }
}
print "done $best\n";
P
    'sequential loops with eval and regex' => <<'P',
my ($k, $d, $s) = (0, 0, 0);
if ($k) {
    while (time < $d) { for (1 .. 9) { } }
    while (time < $d) { for (1 .. 9) { $s += eval "1"; } }
    while (time < $d) { for (1 .. 9) { my $v = "a"; $s += $1 if $v =~ /a(\d)/; } }
}
print "done $s\n";
P
);

my $n = 0;
for my $name (sort keys %programs) {
    my $file = File::Spec->catfile($dir, 'prog' . $n++ . '.pl');
    open my $fh, '>', $file or die "$file: $!";
    print $fh $programs{$name};
    close $fh;
    my $out = `"$^X" "$file" 2>&1`;
    is($? >> 8, 0, "$name: exits cleanly") or diag $out;
    like($out, qr/^done /m, "$name: runs to completion");
    unlike($out, qr/VerifyError|Bad local variable/, "$name: no verifier failure");
}

done_testing;
