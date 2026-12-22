use strict;
use warnings;
use Test::More tests => 2;
use File::Temp qw(tempfile tempdir);

package PerlIO::via::short_layer;
our $PASS = 1;

sub PUSHED { bless {}, $_[0] }
sub WRITE {
    my ($self, $buffer, $fh) = @_;
    return -1 unless $PASS;
    my $ok = print {$fh} $buffer;
    return $ok ? length($buffer) : -1;
}

package main;

my ($fh, $path) = tempfile();
close $fh or die "close temporary output: $!";
my $inc_dir = tempdir(CLEANUP => 1);
open my $short_module, '>', "$inc_dir/short_layer.pm"
    or die "create shadow short-name module: $!";
print {$short_module} 'package PerlIO::via::short_layer; our $PASS = 0; 1;' . "\n"
    or die "write shadow short-name module: $!";
close $short_module or die "close shadow short-name module: $!";

{
    local @INC = ($inc_dir, @INC);
    my $opened = open my $out, '>', $path;
    $opened &&= binmode($out, ':via(short_layer)');
    my $write_ok = eval { print {$out} "layer data\n" or die "print failed"; 1 };
    ok($write_ok, 'short via name does not load a bare module from @INC');
    close $out if $out;
}

open my $read, '<', $path or die "read temporary output: $!";
is(do { local $/; <$read> }, "layer data\n", 'via callback writes through the lower handle');
close $read or die "close temporary input: $!";
unlink $path or die "remove temporary output: $!";
