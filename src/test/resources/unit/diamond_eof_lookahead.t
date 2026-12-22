use strict;
use warnings;
use Test::More tests => 3;
use File::Temp qw(tempfile);

my ($fh, $path) = tempfile();
print {$fh} "line\n" or die "write diamond input: $!";
close $fh or die "close diamond input: $!";

{
    local @ARGV = ($path);
    ok(!eof(), 'argumentless eof starts pending diamond input');
    is($ARGV, $path, 'argumentless eof selects the first input file');
    is(scalar <>, "line\n", 'selected file remains readable after eof lookahead');
}

unlink $path or die "remove diamond input: $!";
