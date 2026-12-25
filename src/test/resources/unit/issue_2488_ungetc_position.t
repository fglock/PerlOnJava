use strict;
use warnings;
use File::Temp qw(tempfile);
use IO::Handle;
use Test::More tests => 7;

sub input_handle {
    my ($handle) = tempfile();
    binmode $handle or die "binmode: $!";
    print {$handle} shift or die "print: $!";
    seek $handle, 0, 0 or die "seek: $!";
    return $handle;
}

my $in = input_handle('abcd');
my $other = input_handle('0123');
my @bytes = map { ord getc $in } 1..3;
$in->ungetc($_) for reverse @bytes;
is(tell($in), 0, 'tell accounts for all bytes pushed back');
is(tell($other), 0, 'pushback does not change another handle position');
is(getc($other), '0', 'another handle reads its own data');
is(getc($in), 'a', 'getc consumes the first pushed back byte');
is(tell($in), 1, 'tell advances when a pushed back byte is consumed');
ok(seek($in, 1, 1), 'relative seek accounts for pushback');
is(getc($in), 'c', 'seek clears pending pushback and reads the new position');
