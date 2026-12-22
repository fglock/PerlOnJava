use strict;
use warnings;
use Test::More tests => 4;
use File::Temp qw(tempfile);

my ($first_fh, $first_path) = tempfile();
print {$first_fh} "file input\n" or die "write file input: $!";
close $first_fh or die "close file input: $!";
my ($stdin_fh, $stdin_path) = tempfile();
print {$stdin_fh} "stdin input\n" or die "write stdin input: $!";
close $stdin_fh or die "close stdin input: $!";

{
    local @ARGV = ($first_path);
    is(scalar <>, "file input\n", 'diamond reads its explicit file');
    is(scalar <>, undef, 'diamond reaches the end of the explicit traversal');
    open STDIN, '<', $stdin_path or die "reopen STDIN: $!";
    @ARGV = ();
    ok(!eof(), 'argumentless eof follows reopened STDIN');
    is(scalar <>, "stdin input\n", 'diamond reads reopened STDIN');
}

close STDIN;
unlink $first_path, $stdin_path or die "remove temporary inputs: $!";
