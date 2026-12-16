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

package GlobalDestructCycle;

sub DESTROY {
    my $path = $_[0]->{path};
    my $name = $_[0]->{name};
    open my $fh, '>>', $path or die "open log: $!";
    print {$fh} "$name\n";
    close $fh;
}

package main;

my $first = bless { path => $ARGV[0], name => 'first' }, 'GlobalDestructCycle';
my $second = bless { path => $ARGV[0], name => 'second' }, 'GlobalDestructCycle';
$first->{other} = $second;
$second->{other} = $first;
CHILD
    close $script_fh or die "close child script: $!";

    my $runner = $^X eq 'jperl' ? './jperl' : $^X;
    my $status = system('timeout', '60', $runner, $script_name, $log_name);
    is($status, 0, 'child process exits cleanly');

    open my $read_fh, '<', $log_name or die "read log: $!";
    my @destroyed = sort grep { length } map { chomp; $_ } <$read_fh>;
    close $read_fh;
    unlink $script_name;
    unlink $log_name;

    is_deeply(\@destroyed, [qw(first second)],
        'global destruction invokes DESTROY for every object in a reference cycle');
}
