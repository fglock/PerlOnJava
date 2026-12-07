package Issue2341::QuotedConstraint;
use strict;
use warnings;
use Type::Library -base;
use Type::Utils -all;
use Sub::Quote 'quote_sub';
our $ReadableFilePath = declare 'ReadableFilePath',
    constraint => quote_sub q{ -e $_ && -r $_ };
1;
