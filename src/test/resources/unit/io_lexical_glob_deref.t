use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);

my $dir = tempdir(CLEANUP => 1);

sub mk_scalar {
    my ($path) = @_;
    open(my $fh, '+>', $path) or die $!;
    print $fh 'hello';
    my $x = *$fh;
    return $x;
}

sub mk_hashref {
    my ($path) = @_;
    open(my $fh, '+>', $path) or die $!;
    print $fh 'world';
    my %h;
    $h{fh} = *$fh;
    return \%h;
}

sub mk_inner_block {
    my ($path) = @_;
    my $outer;
    {
        open(my $fh, '+>', $path) or die $!;
        print $fh 'block';
        $outer = *$fh;
    }
    return $outer;
}

my $r1 = mk_scalar("$dir/s.dat");
ok(seek($r1, 0, 0), 'seek on *$fh returned in scalar succeeds');
my $b1 = '';
is(read($r1, $b1, 5), 5, 'read on *$fh returned in scalar reads 5 bytes');
is($b1, 'hello', 'content from *$fh returned in scalar matches');
ok(close($r1), 'close on *$fh returned in scalar succeeds');

my $h = mk_hashref("$dir/h.dat");
ok(seek($h->{fh}, 0, 0), 'seek on *$fh stored in hashref succeeds');
my $b2 = '';
is(read($h->{fh}, $b2, 5), 5, 'read on *$fh stored in hashref reads 5 bytes');
is($b2, 'world', 'content from *$fh stored in hashref matches');
ok(close($h->{fh}), 'close on *$fh stored in hashref succeeds');

my $r3 = mk_inner_block("$dir/b.dat");
ok(seek($r3, 0, 0), 'seek on *$fh copied out of inner block succeeds');
my $b3 = '';
is(read($r3, $b3, 5), 5, 'read on *$fh copied out of inner block reads 5 bytes');
is($b3, 'block', 'content from *$fh copied out of inner block matches');
ok(close($r3), 'close on *$fh copied out of inner block succeeds');

done_testing();
