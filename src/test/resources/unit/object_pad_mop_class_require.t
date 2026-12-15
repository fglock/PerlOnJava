use strict;
use warnings;
use Test::More;
use lib 'src/main/perl/lib';

ok(require Object::Pad::MOP::Class, 'Object::Pad MOP class module can be required');
ok($INC{'Object/Pad/MOP/Class.pm'}, 'require records the MOP class module path');

done_testing();
