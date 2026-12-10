use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);
use File::Spec;

# A large main program with many sequential loops must compile on the JVM
# backend. Its frame computation is too expensive when every loop and
# temporary keeps a distinct local slot. With the interpreter fallback
# disabled, a compilation failure is fatal instead of silently slower.
# Standard Perl ignores the variable.
local $ENV{JPERL_DISABLE_INTERPRETER_FALLBACK} = 1;

my $branches = 7;
my $src = <<'P';
use strict;
use warnings;
my ($kind, $x, $sink, $closure, $eval_id) = (@ARGV ? $ARGV[0] : 'b3', 0, 0, sub { 1 }, 0);
my @lines = ('{"n":1}', '{"n":2}');
while (my $line = shift @lines) {
    my $deadline = 3;
    my $operations = 0;
    my $started = 0;
P
for my $i (0 .. $branches - 1) {
    my $head = $i == 0 ? 'if' : 'elsif';
    my $body = $i % 3 == 0 ? '$sink += $closure->();'
             : $i % 3 == 1 ? 'my $v = "alpha-1234"; $sink += $1 if $v =~ /alpha-(\d{4})/;'
             :               '$sink += eval "1 + ' . $i . '";';
    $src .= <<"P";
    $head (\$kind eq 'b$i') {
        while (\$started < \$deadline) {
            for (1 .. 5) { $body }
            \$operations += 5;
            \$started++;
        }
    }
P
}
$src .= <<'P';
    else {
        while ($started < $deadline) {
            for (1 .. 5) { $x++; $sink += $x; }
            $started++;
        }
    }
}
print "done $sink\n";
P

my $dir = tempdir(CLEANUP => 1);
my $file = File::Spec->catfile($dir, 'large_main.pl');
open my $fh, '>', $file or die "$file: $!";
print $fh $src;
close $fh;

my $out = `"$^X" "$file" b3 2>&1`;
is($? >> 8, 0, 'large main program exits cleanly') or diag $out;
like($out, qr/^done \d+$/m, 'large main program runs to completion');
unlike($out, qr/LimitExceeded|Too many operations|Unexpected runtime error/,
    'no frame-computation failure');

done_testing;
