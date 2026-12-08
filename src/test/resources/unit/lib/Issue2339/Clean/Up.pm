package Issue2339::Clean::Up;

use strict;
use warnings;

sub not { not_okay() }

sub import {
    require Issue2339::Clean;
    Issue2339::Clean->import('not_okay', {
        clean => 'import',
        -caller => 'Issue2339::Clean::Up',
    });
}

sub okay { 1 }

1;
