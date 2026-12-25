use strict;
use warnings;
use File::Spec;
use IO::Handle;
use Test::More tests => 1;
sub next_fd {
    open my $h, '>', File::Spec->devnull or die "open: $!";
    my $fd = fileno $h;
    close $h or die "close: $!";
    return $fd;
}
open my $saved, '>&', \*STDOUT or die "save stdout: $!";
close STDOUT or die "close stdout: $!";
my $before = next_fd();
for (1 .. 4) {
    open \*STDOUT, '>' . File::Spec->devnull or die "proxy stdout: $!";
    my $borrow = IO::Handle->new;
    open $borrow, '>&=STDOUT' or die "borrow stdout: $!";
    my $copy = IO::Handle->new;
    open $copy, '>&STDOUT' or die "copy stdout: $!";
    open my $target, '>', File::Spec->devnull or die "open target: $!";
    open \*STDOUT, '>&' . fileno($target) or die "redirect stdout: $!";
    print STDOUT "capture\n" or die "write stdout: $!";
    open \*STDOUT, '>&' . fileno($copy) or die "restore stdout: $!";
    close $copy or die "close copy: $!";
    close \*STDOUT or die "close restore: $!";
    close $borrow or die "close borrow: $!";
    close $target or die "close target: $!";
}
my $after = next_fd();
open STDOUT, '>&', $saved or die "restore final stdout: $!";
is($after, $before, 'standard handle redirections recycle descriptors');
