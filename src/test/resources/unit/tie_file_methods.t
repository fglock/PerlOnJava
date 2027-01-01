use strict;
use warnings;
use Test::More;
use Fcntl qw(O_RDWR LOCK_EX LOCK_UN);
use File::Temp qw(tempfile);
use Tie::File;

my ($fh, $name) = tempfile(UNLINK => 1);
print {$fh} "alpha\nbeta\ngamma\n";
close $fh or die "close: $!";

my $tied = tie my @lines, 'Tie::File', $name, mode => O_RDWR, autochomp => 0
    or die "tie failed: $!";
isa_ok($tied, 'Tie::File', 'tied object');

ok(eval { $tied->flock(LOCK_EX); 1 }, 'flock(LOCK_EX) succeeds')
    or diag("flock(LOCK_EX) died: $@");
ok(eval { $tied->flock(LOCK_UN); 1 }, 'flock(LOCK_UN) succeeds')
    or diag("flock(LOCK_UN) died: $@");

is($tied->autochomp, 0, 'autochomp getter reflects initial option 0');
$tied->autochomp(1);
is($tied->autochomp, 1, 'autochomp setter updates to 1');
is($lines[0], 'alpha', 'autochomp(1) strips trailing newline');

is($tied->offset(0), 0, 'offset(0) is 0');
is($tied->offset(1), 6, 'offset(1) is 6');
ok(eval { $tied->discard_offsets; 1 }, 'discard_offsets succeeds')
    or diag("discard_offsets died: $@");

$tied->defer;
$lines[1] = 'BETA';
{
    open my $rfh, '<', $name or die "open: $!";
    local $/;
    my $disk = <$rfh>;
    close $rfh;
    like($disk, qr/beta/, 'deferred write not yet flushed to disk');
}
$tied->flush;
{
    open my $rfh, '<', $name or die "open: $!";
    local $/;
    my $disk = <$rfh>;
    close $rfh;
    like($disk, qr/BETA/, 'flush writes deferred changes to disk');
}

$tied->defer;
$lines[2] = 'GAMMA_DISCARDED';
$tied->discard;
is($lines[2], 'gamma', 'discard reverts deferred change');

ok(eval { $tied->autodefer(1); 1 }, 'autodefer(1) succeeds')
    or diag("autodefer died: $@");

undef $tied;
untie @lines;

done_testing();
