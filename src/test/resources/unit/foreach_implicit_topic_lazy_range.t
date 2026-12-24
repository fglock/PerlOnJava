use strict;
use warnings;
use Test::More;

# An implicit-topic foreach over a range must iterate the range directly.
# Expanding the range first makes each loop entry cost time and memory
# proportional to the range, even when the loop leaves early.

sub leave_early {
    my ($limit) = @_;
    my $sum = 0;
    for (1 .. 4_000_000_000) {
        $sum += $_;
        last if $_ >= $limit;
    }
    return $sum;
}

is(leave_early(4), 10, 'a huge range is not expanded before the first iteration');

sub endpoint_snapshot {
    my ($first, $last) = @_;
    my @seen;
    for ($first .. $last) {
        push @seen, $_;
        $first = 100;
        $last = 0;
    }
    return "@seen";
}

is(endpoint_snapshot(2, 5), '2 3 4 5',
    'range endpoints are read once when the loop is entered');

sub writable_topic {
    my @seen;
    for (1 .. 3) {
        $_ *= 10;
        push @seen, $_;
    }
    return "@seen";
}

is(writable_topic(), '10 20 30', 'each range element is a modifiable topic');

sub nested_ranges {
    my @seen;
    for (1 .. 2) {
        my $outer = $_;
        for ('a' .. 'c') {
            push @seen, "$outer$_";
        }
        push @seen, $_;
    }
    return "@seen";
}

is(nested_ranges(), '1a 1b 1c 1 2a 2b 2c 2',
    'nested implicit-topic range loops restore the outer topic');

our $topic_seen;
sub read_topic { $topic_seen .= $_ }

sub callee_sees_topic {
    $topic_seen = '';
    read_topic() for 'x' .. 'z';
    for (7 .. 9) { read_topic() }
    return $topic_seen;
}

is(callee_sees_topic(), 'xyz789', 'a called subroutine sees the range topic');

$_ = 'kept';
leave_early(2);
is($_, 'kept', 'the outer topic is restored after the loop');

done_testing;
