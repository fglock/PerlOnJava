package Issue2341::IndirectUtf8;

use strict;
use warnings;
no utf8;

sub import {
    strict->import;
    warnings->import;
    utf8->import;
    require Issue2341::QuotedConstraint;
}

1;
