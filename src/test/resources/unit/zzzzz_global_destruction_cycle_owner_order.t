use strict;
use warnings;
use Test::More tests => 2;
use File::Temp qw(tempfile);

SKIP: {
    skip 'nested launcher is unavailable on Windows', 2
        if $^O eq 'MSWin32';

    my ($log_fh, $log_name) = tempfile();
    close $log_fh;

    my ($script_fh, $script_name) = tempfile(SUFFIX => '.pl');
    print {$script_fh} <<'CHILD';
use strict;
use warnings;

package GlobalDestructPadding;
sub DESTROY { }

package GlobalDestructHolder;
sub DESTROY {
    open my $fh, '>>', $_[0]->{path} or die "open log: $!";
    print {$fh} "holder\n";
    close $fh;
}

package GlobalDestructResource;
sub DESTROY {
    open my $fh, '>>', $_[0]->{path} or die "open log: $!";
    print {$fh} "resource\n";
    close $fh;
}

package GlobalDestructBridge;
sub DESTROY { }

package main;

my @padding = map { bless {}, 'GlobalDestructPadding' } 1 .. 3;
my $resource = bless { path => $ARGV[0] }, 'GlobalDestructResource';
my $bridge = bless {}, 'GlobalDestructBridge';
my $holder = bless {
    path => $ARGV[0],
    resource => $resource,
    bridge => $bridge,
}, 'GlobalDestructHolder';
$bridge->{holder} = $holder;
CHILD
    close $script_fh or die "close child script: $!";

    my $runner = $^X eq 'jperl' ? './jperl' : $^X;
    my $status = system('timeout', '60', $runner, $script_name, $log_name);
    is($status, 0, 'child process exits cleanly');

    open my $read_fh, '<', $log_name or die "read log: $!";
    my @destroyed = grep { /^(?:holder|resource)$/ }
        map { chomp; $_ } <$read_fh>;
    close $read_fh;
    unlink $script_name;
    unlink $log_name;

    is_deeply(\@destroyed, [qw(holder resource)],
        'global destruction invokes a cyclic owner before its contained resource');
}
