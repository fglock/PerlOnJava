use strict;
use warnings;
use File::Temp qw(tempfile);
use Test::More;

my $child = q{
    package LocalFatalSink;
    sub TIEHANDLE {
        my ($class, $file) = @_;
        open my $log, '>', $file or die "open diagnostic log: $!";
        return bless { log => $log }, $class;
    }
    sub PRINT {
        my $self = shift;
        print { $self->{log} } @_;
    }

    package main;
    tie *STDERR, 'LocalFatalSink', $ARGV[0] or die "tie diagnostic log: $!";
    END { untie *STDERR }
    $SIG{__DIE__} = sub { print STDERR 'handler: ', @_ };
    if ($ARGV[1] eq 'explicit') {
        die "explicit error\n";
    }
    my %values = %{ \0 };
};

for my $case ('explicit', 'implicit') {
    my ($temp, $path) = tempfile(UNLINK => 1);
    close $temp or die "close diagnostic log: $!";
    my $status = system { $^X } $^X, '-e', $child, $path, $case;
    ok($status > 0, "the $case fatal error exits unsuccessfully");

    open my $log, '<', $path or die "read diagnostic log: $!";
    my $diagnostics = do { local $/; <$log> };
    my $pattern = $case eq 'explicit' ? qr/explicit error/ : qr/Not a HASH reference/;
    like($diagnostics, qr/^handler: $pattern/m, "the $case error calls the die handler");
    like($diagnostics, qr/^$pattern/m, "the $case error reaches tied STDERR before END");
}

done_testing;
