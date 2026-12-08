package Issue2341::QuotedConstraint;
use strict;
use warnings;
our $readable_file_path_constraint = q{ -e $_ && -r $_ };
1;
