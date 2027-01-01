use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

my ($tfh, $path) = tempfile(UNLINK => 1);
print $tfh "first\nsecond\n";
close($tfh);

# 1. Source stays open, readable, and closable after open my $dup, '<&', $fh
{
    open my $fh, '<', $path or die "open: $!";
    open my $dup, '<&', $fh or die "dup: $!";
    ok(defined(fileno($fh)), 'source lexical handle stays open after dup');
    ok(defined(fileno($dup)), 'duplicate lexical handle is open');

    my $line1 = <$fh>;
    is($line1, "first\n", 'source handle is readable after dup');

    # Re-dup from the duplicate
    open my $dup2, '<&', $dup or die "re-dup: $!";
    ok(defined(fileno($dup2)), 're-dup handle is open');

    ok(close($fh), 'source handle can be closed after dup');
    ok(!defined(fileno($fh)), 'source handle fileno is undef after close');

    my $line2 = <$dup>;
    is($line2, "second\n", 'duplicate remains readable after source is closed');
    ok(close($dup), 'duplicate handle closes cleanly');
    ok(close($dup2), 're-dup handle closes cleanly');
}

# 2. Predeclared lexical dup target
{
    open my $fh, '<', $path or die "open: $!";
    my $dup;
    open $dup, '<&', $fh or die "dup predeclared: $!";
    ok(defined(fileno($fh)), 'source stays open with predeclared dup');
    ok(defined(fileno($dup)), 'predeclared dup is open');
    ok(close($fh), 'close source with predeclared dup');
    ok(close($dup), 'close predeclared dup');
}

# 3. Duplicate returned from a do block
{
    open my $fh, '<', $path or die "open: $!";
    my $dup = do {
        open my $d, '<&', $fh or die "dup in do: $!";
        $d;
    };
    ok(defined(fileno($fh)), 'source stays open after do-block dup');
    ok(defined(fileno($dup)), 'dup returned from do-block is open');
    ok(close($fh), 'close source after do-block dup');
    ok(close($dup), 'close do-block dup');
}

# 4. SelfLoader-style dup/close sequence on DATA handle
{
    my $fh = \*main::DATA;
    if (1) {
        open my $nfh, '<&', $fh or die "reopen: $!";
        ok(close($fh), 'close DATA handle after dup');
        ok(open($fh, '<&', $nfh), 'reopen DATA handle from dup');
        ok(close($nfh), 'close temporary dup after reopen');
    }
    my @lines = <$fh>;
    is(scalar(@lines), 2, 'read 2 lines from reopened DATA handle');
    is($lines[0], "alpha\n", 'first DATA line matches');
    is($lines[1], "beta\n", 'second DATA line matches');
}

done_testing();

__DATA__
alpha
beta
