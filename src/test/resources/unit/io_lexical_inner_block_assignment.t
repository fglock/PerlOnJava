use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

sub open_in_if_and_assign {
    my ($file) = @_;
    if (!ref($file)) {
        open(my $fh, '<', $file) or return undef;
        $file = $fh;
    }
    my $buf = '';
    my $n = sysread($file, $buf, 64);
    my $ok_close = close($file);
    return ($n, $buf, $ok_close);
}

sub open_in_bare_block_and_assign {
    my ($path) = @_;
    my $outer;
    {
        open(my $fh, '<', $path) or return undef;
        $outer = $fh;
    }
    my $buf = '';
    my $n = read($outer, $buf, 64);
    my $ok_close = close($outer);
    return ($n, $buf, $ok_close);
}

sub open_in_while_once_and_assign {
    my ($path) = @_;
    my $outer;
    my $done = 0;
    while (!$done) {
        $done = 1;
        open(my $fh, '<', $path) or return undef;
        $outer = $fh;
    }
    my $buf = '';
    my $n = sysread($outer, $buf, 64);
    my $ok_close = close($outer);
    return ($n, $buf, $ok_close);
}

sub open_in_if_and_return {
    my ($path) = @_;
    if (1) {
        open(my $fh, '<', $path) or return undef;
        return $fh;
    }
}

my ($tfh, $path) = tempfile(UNLINK => 1);
print $tfh "hello inner block\n";
close($tfh);

my ($n1, $b1, $c1) = open_in_if_and_assign($path);
is($n1, 18, 'sysread after if-block exit returns byte count');
is($b1, "hello inner block\n", 'sysread after if-block exit reads content');
ok($c1, 'close after if-block exit succeeds');

my ($n2, $b2, $c2) = open_in_bare_block_and_assign($path);
is($n2, 18, 'read after bare-block exit returns byte count');
is($b2, "hello inner block\n", 'read after bare-block exit reads content');
ok($c2, 'close after bare-block exit succeeds');

my ($n3, $b3, $c3) = open_in_while_once_and_assign($path);
is($n3, 18, 'sysread after while-block exit returns byte count');
is($b3, "hello inner block\n", 'sysread after while-block exit reads content');
ok($c3, 'close after while-block exit succeeds');

my $ret_fh = open_in_if_and_return($path);
ok(defined($ret_fh), 'returned handle from inner if-block is defined');
my $b4 = '';
my $n4 = sysread($ret_fh, $b4, 64);
is($n4, 18, 'sysread on returned inner-block handle succeeds');
is($b4, "hello inner block\n", 'sysread on returned inner-block handle reads content');
ok(close($ret_fh), 'close on returned inner-block handle succeeds');

done_testing();
