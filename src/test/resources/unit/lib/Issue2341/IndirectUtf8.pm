package Issue2341::IndirectUtf8;

use strict;
use warnings;
no utf8;
use Import::Into;
use Module::Runtime;

sub import {
    my $caller = caller;
    strict->import::into($caller);
    warnings->import::into($caller);
    utf8->import::into($caller);
    Module::Runtime::require_module('Issue2341::QuotedConstraint');
}

1;
