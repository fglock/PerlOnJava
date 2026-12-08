use strict;
use warnings;
use feature 'state';

if (@ARGV && $ARGV[0] eq '--race-child') {
    require threads;
    open STDERR, '>&', STDOUT or die "Cannot combine child output: $!";

    sub InLongSleep {
        state $which = 0;
        sleep(60) unless $which++;
        return '0042';
    }

    sub InQuick {
        return sprintf '%x', ord 'C';
    }

    my $slow = threads->create(sub {
        my $property = '\p{InLongSleep}';
        qr/$property/;
        return 1;
    });

    my @quick = map {
        threads->create(sub {
            sleep 1;
            my $property = '\p{InQuick}';
            return ('C' =~ /$property/) && ('D' !~ /$property/);
        });
    } 1 .. 8;

    my $success = 0;
    $success += $_->join for @quick;
    print $success;
    $slow->detach;
    exit 0;
}

require Test::More;
Test::More->import(tests => 2);

my $child_output = '';
my $started = open my $pipe, '-|', $^X, $0, '--race-child';
ok($started, 'started child process with overlapping user properties');

my $closed = 0;
my $child_status = 0;
if ($started) {
    local $/;
    $child_output = <$pipe> // '';
    $closed = close $pipe;
    $child_status = $?;
}
my $child_ok = $closed && $child_output eq '8';
diag("child status=$child_status output=<$child_output>") unless $child_ok;
is($child_ok, 1,
    'unrelated properties resolve while another thread defines a property');
