# This is free software; you may redistribute it and/or modify it under the
# same terms as Perl itself.

package XML::LibXML::Devel;

use strict;
use warnings;
use Exporter ();
use XML::LibXML ();

our $VERSION = $XML::LibXML::VERSION;
our @ISA = qw(Exporter);
our @EXPORT_OK = qw(
    node_to_perl
    node_from_perl
    refcnt_inc
    refcnt_dec
    refcnt
    fix_owner
);
our %EXPORT_TAGS = (all => \@EXPORT_OK);

1;
