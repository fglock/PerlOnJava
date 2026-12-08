use strict;
use warnings;
use Fcntl qw(:flock);
use File::Temp qw(tempdir);
use Test::More;

my $path = tempdir(CLEANUP => 1) . '/lock';

sub acquire_then_return {
    open my $fh, '>>', $path or die "open lock file: $!";
    flock($fh, LOCK_EX | LOCK_NB) or die "first flock: $!";
}

acquire_then_return();

open my $next, '>>', $path or die "open second lock file: $!";
ok(flock($next, LOCK_EX | LOCK_NB),
    'scope exit releases the lexical handle lock');
close $next or die "close second lock file: $!";

done_testing();
