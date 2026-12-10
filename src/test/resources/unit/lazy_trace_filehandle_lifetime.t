use strict;
use warnings;
use File::Temp qw(tempfile);
use IO::Handle;
use Test::More tests => 2;

{
    package LazyTraceFilehandleFixture;

    sub new { bless {}, shift }

    sub debugfh {
        my $self = shift;
        return $self->{_debugfh} = $_[0] if @_;
        return $self->{_debugfh} || $self->_build_debugfh;
    }

    sub _build_debugfh {
        my $fh;
        my $debug_env = $ENV{DBIC_TRACE};
        if (defined($debug_env) and ($debug_env =~ /=(.+)$/)) {
            open($fh, '>>', $1) or die "Cannot open trace file $1: $!";
        } else {
            open($fh, '>&STDERR') or die "dup STDERR: $!";
        }
        $fh->autoflush(1);
        $fh;
    }

    sub print {
        my ($self, $message) = @_;
        my $fh = $self->debugfh;
        $fh->print($message);
    }

    sub query_start {
        my ($self, $sql, @bind) = @_;
        my $message = "$sql: " . join(', ', @bind) . "\n";
        $self->print($message);
    }
}

my ($old_fh, $old_path) = tempfile();
close $old_fh or die "close old trace file: $!";
my ($probe, $trace_path) = tempfile();
close $probe or die "close trace probe: $!";
unlink $trace_path or die "remove trace probe: $!";

my $trace = LazyTraceFilehandleFixture->new;
open my $first_fh, '>>', $old_path or die "open old trace file: $!";
$trace->debugfh($first_fh);
$trace->query_start('SELECT before');
$trace->debugfh(undef);

{
    local $ENV{DBIC_TRACE} = "=$trace_path";
    $trace->query_start('SELECT after');
}

open my $read_fh, '<', $trace_path or die "open trace output: $!";
my @lines = <$read_fh>;
is(scalar @lines, 1, 'lazy environment trace handle remains live through query_start');
like($lines[0] // '', qr/^SELECT after:/, 'query output reaches the environment trace path');
close $read_fh or die "close trace output: $!";
close $first_fh or die "close old trace handle: $!";
unlink $old_path or die "remove old trace file: $!";
unlink $trace_path or die "remove trace output: $!";
