use strict;
use warnings;
use Test::More;
use version;

my $v = version->new('.997');
ok($v > version->new(0), 'version->new(".997") > version->new(0)');
is($v->stringify, '.997', 'stringify preserves ".997"');
is($v->numify, '0.997', 'numify returns 0.997');
is($v->normal, 'v0.997.0', 'normal returns v0.997.0');
ok(!$v->is_qv, '".997" is not qv');

my $v9 = version->new('.9');
is($v9->normal, 'v0.900.0', 'version->new(".9")->normal is v0.900.0');
ok($v > $v9, '".997" > ".9"');

done_testing();
