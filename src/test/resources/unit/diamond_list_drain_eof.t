use strict;
use warnings;
use Test::More tests => 2;
use File::Temp qw(tempfile);

my ($fh, $path) = tempfile();
print {$fh} "first\nsecond\n" or die "write diamond input: $!";
close $fh or die "close diamond input: $!";

{
    local @ARGV = ($path);
    my @lines = <>;
    is(scalar @lines, 2, 'diamond list read drains the file');
    ok(eof, 'argumentless eof stays on the exhausted diamond traversal');
}

unlink $path or die "remove diamond input: $!";
