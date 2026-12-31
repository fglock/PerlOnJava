package List::MoreUtils::XS;

use strict;
use warnings;
use Exporter 'import';
use XSLoader ();

our $VERSION = '0.430';
our @EXPORT_OK = qw(part);

XSLoader::load(__PACKAGE__, $VERSION);

1;

__END__

=head1 NAME

List::MoreUtils::XS - Java backend for the List::MoreUtils part function

=head1 DESCRIPTION

This private PerlOnJava backend supplies the C<part> entry point from
List-MoreUtils-XS 0.430. The upstream List::MoreUtils module selects it
through its ordinary backend lookup and continues to use List::MoreUtils::PP
for functions absent here. Setting C<LIST_MOREUTILS_PP> selects the upstream
pure-Perl implementation.

=head1 COPYRIGHT AND LICENSE

Some parts copyright 2011 Aaron Crane.

Copyright 2004 - 2010 by Tassilo von Parseval.

Copyright 2013 - 2017 by Jens Rehsack.

The upstream code added with 0.417 or later is licensed under the Apache
License, Version 2.0. See C<List/MoreUtils/XS-LICENSE.txt>. Earlier upstream
code is licensed under the same terms as Perl itself, either Perl version
5.8.4 or, at your option, any later version of Perl 5 you may have available.

=cut
