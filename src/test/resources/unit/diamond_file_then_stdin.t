use strict;
use warnings;
use Test::More tests => 2;
use File::Temp qw(tempfile);

my ($file_fh, $file_path) = tempfile();
print {$file_fh} "first file\n" or die "write first diamond file: $!";
close $file_fh or die "close first diamond file: $!";
open STDIN, '<', $file_path or die "redirect STDIN to input file: $!";
{
    local @ARGV = ($file_path, '-');
    is(scalar <>, "first file\n", 'diamond reads the file before STDIN');
    is(scalar <>, "first file\n", 'diamond continues to the same STDIN file');
}
close STDIN or die "close redirected STDIN: $!";
unlink $file_path or die "remove first diamond file: $!";
