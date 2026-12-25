use strict;
use warnings;
use Test::More tests => 2;

use IO::Socket::SSL 'inet4';

ok(IO::Socket::SSL->can('new'), 'IO::Socket::SSL loads with the inet4 directive');
ok(IO::Socket::SSL->isa('IO::Socket::INET'), 'inet4 selects the IPv4 socket parent');
