use strict;
use warnings;
use Test::More tests => 2;

use ExtUtils::MM;

my $mm = MM->new({ NAME => 'AnyEventAIO' });
isa_ok($mm, 'MM', 'hash-reference constructor returns MM object');
is($mm->{NAME}, 'AnyEventAIO', 'constructor retains named attributes');
