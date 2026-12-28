package Text::LevenshteinXS;

use strict;
use warnings;
require Exporter;

our @ISA = qw(Exporter);
our @EXPORT = qw(distance);
our @EXPORT_OK = qw(distance);
our $VERSION = '0.03';

if (defined &Internals::jperl_mark_pseudo_constant) {
    require XSLoader;
    XSLoader::load(__PACKAGE__);
} else {
    sub distance {
        my ($left, $right) = @_;
        $left = defined($left) ? "$left" : '';
        $right = defined($right) ? "$right" : '';
        utf8::encode($left);
        utf8::encode($right);
        my @left = unpack('C*', $left);
        my @right = unpack('C*', $right);
        if (@left < @right) {
            my @swap = @left;
            @left = @right;
            @right = @swap;
        }

        my @previous = 0 .. @right;
        for my $i (1 .. @left) {
            my @current = ($i);
            for my $j (1 .. @right) {
                my $cost = $left[$i - 1] eq $right[$j - 1] ? 0 : 1;
                $current[$j] = min(
                    $current[$j - 1] + 1,
                    $previous[$j] + 1,
                    $previous[$j - 1] + $cost,
                );
            }
            @previous = @current;
        }
        return $previous[@right];
    }

    sub min {
        my $minimum = shift;
        for my $value (@_) {
            $minimum = $value if $value < $minimum;
        }
        return $minimum;
    }
}

1;
