use strict;
use warnings;
use Test::More;
use Variable::Magic qw(wizard cast dispell);

my @sets;
my @contexts;
my $wiz = wizard(
    data => sub { return $_[1] },
    set => sub {
        my ($variable, $data) = @_;
        push @sets, [ref($variable), $$variable, $data];
        push @contexts, defined(wantarray) ? (wantarray ? 'list' : 'scalar') : 'void';
    },
);

my $value = 7;
ok(cast($value, $wiz, 'tag'), 'cast attaches a set wizard');
$value = 12;
is_deeply(shift @sets, ['SCALAR', 12, 'tag'], 'assignment callback sees the variable, new value, and wizard data');
is(shift @contexts, 'scalar', 'set callback runs in scalar context');

++ $value;
is_deeply(shift @sets, ['SCALAR', 13, 'tag'], 'increment triggers set magic after changing the value');
is(shift @contexts, 'scalar', 'increment callback runs in scalar context');
is_deeply(\@sets, [], 'increment triggers set magic once');
--$value;
is_deeply(shift @sets, ['SCALAR', 12, 'tag'], 'decrement triggers set magic after changing the value');
is(shift @contexts, 'scalar', 'decrement callback runs in scalar context');
is_deeply(\@sets, [], 'decrement triggers set magic once');

ok(dispell($value, $wiz), 'dispell removes set magic');
$value = 21;
is(scalar @sets, 0, 'dispell prevents subsequent set callbacks');

done_testing();
