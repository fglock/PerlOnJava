package Mouse::Object;

use strict;
use warnings;
use XSLoader ();

# Keep Mouse's Perl metaclass and object initialization. Only the constructor
# dispatch boundary needs to behave like XS for BUILDARGS method modifiers.
unless ($ENV{MOUSE_PUREPERL} || $ENV{PERL_ONLY}) {
    XSLoader::load('Mouse::Object');
}

1;
