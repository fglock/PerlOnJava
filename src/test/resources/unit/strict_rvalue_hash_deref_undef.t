use strict;
use warnings;
use Test::More;

# `%$undef` as an assignment source is an rvalue dereference and dies under
# strict refs; `keys %$undef` and call arguments autovivify instead.

my $x;
my $r = eval { my %copy = %$x; 1 };
ok !$r, 'my %h = %$undef dies';
like $@, qr/^Can't use an undefined value as a HASH reference/, 'message';

my $y;
my %h;
$r = eval { %h = %$y; 1 };
ok !$r, '%h = %$undef dies';

my $z;
$r = eval { my @l = %$z; 1 };
ok !$r, 'my @l = %$undef dies';

my $ok = { a => 1 };
my %copy = %$ok;
is_deeply \%copy, { a => 1 }, 'defined reference still copies';

my $v;
my @k = keys %$v;
is ref($v), 'HASH', 'keys %$undef still autovivifies';

done_testing;
