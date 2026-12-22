use strict;
use warnings;
use Test::More tests => 3;
use File::Temp qw(tempfile);

my ($source, $path) = tempfile();
print {$source} "reopened stdin\nsecond line\n" or die "write STDIN source: $!";
close $source or die "close STDIN source: $!";
open STDIN, '<', $path or die "reopen STDIN: $!";

my $input;
open $input, '-' or die "open dash handle: $!";
is(scalar <$input>, "reopened stdin\n", 'two-argument open dash reads reopened STDIN');
ok(close($input), 'dash handle closes independently');
is(scalar <STDIN>, "second line\n", 'closing dash handle leaves STDIN open');

close STDIN or die "close reopened STDIN: $!";
unlink $path or die "remove STDIN source: $!";
