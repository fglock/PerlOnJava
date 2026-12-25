package Issue2484Constant;
use strict;
use warnings;
use overload ();

sub active {
    my $hints = (caller 1)[10];
    return $hints && $hints->{'Issue2484Constant/active'};
}

sub import {
    $^H{'Issue2484Constant/active'} = 1;
    overload::constant qr => sub {
        my ($raw, $cooked, $kind) = @_;
        return $cooked unless active() && $kind eq 'qq';
        return '(?<word>[^"\\\\]*)';
    };
}

1;
