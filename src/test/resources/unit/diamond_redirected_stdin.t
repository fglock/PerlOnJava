use strict;
use warnings;
use Test::More tests => 1;

pipe(my $stdin_read, my $stdin_write) or die "create redirected STDIN pipe: $!";
print {$stdin_write} "pipe input\n" or die "write redirected STDIN pipe: $!";
close $stdin_write or die "close redirected STDIN writer: $!";
open STDIN, '<&', $stdin_read or die "redirect STDIN: $!";
{
    local @ARGV = ();
    is(scalar <>, "pipe input\n", 'diamond reads redirected STDIN with empty ARGV');
}
close STDIN or die "close redirected STDIN: $!";
