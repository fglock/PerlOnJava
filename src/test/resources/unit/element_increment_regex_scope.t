use strict;
use warnings;
use Test::More;

# A subroutine whose body only increments and reads hash elements needs no
# regex state snapshot of its own. Callbacks reached from the increment must
# still leave the caller's match variables unchanged.

{
    package ElementIncrementTiedHash;
    sub TIEHASH  { bless { data => {} }, shift }
    sub FETCH    { 'fetch' =~ /(fetch)/; $_[0]{data}{$_[1]} }
    sub STORE    { 'store' =~ /(store)/; $_[0]{data}{$_[1]} = $_[2] }
    sub EXISTS   { exists $_[0]{data}{$_[1]} }
    sub DELETE   { delete $_[0]{data}{$_[1]} }
    sub FIRSTKEY { my @k = keys %{ $_[0]{data} }; $k[0] }
    sub NEXTKEY  { undef }
}
{
    package ElementIncrementOverload;
    use overload
        '++' => sub { 'overload' =~ /(overload)/; $_[0]{n}++; $_[0] },
        '--' => sub { 'overload' =~ /(overload)/; $_[0]{n}--; $_[0] },
        '0+' => sub { $_[0]{n} },
        fallback => 1;
}
{
    package ElementIncrementCounter;
    sub tick { $_[0]->{x}++; $_[0]->{y}++; $_[0]->{x} + $_[0]->{y} }
    sub down { --$_[0]{x}; $_[0]{x}-- ; $_[0]{x} }
    sub bump_list { $_[0]->[1]++; $_[0]->[1] }
}

my $plain = bless { x => 0, y => 0 }, 'ElementIncrementCounter';
'outer' =~ /(outer)/;
is($plain->tick, 2, 'plain hash increments return their sum');
is($plain->tick, 4, 'second call sees updated elements');
is($1, 'outer', 'plain increment keeps the caller match');
is(ElementIncrementCounter::down($plain), 0, 'prefix and postfix decrement');
is($1, 'outer', 'decrement keeps the caller match');
my $list = [0, 5];
is(ElementIncrementCounter::bump_list($list), 6, 'array element increment');
is($1, 'outer', 'array element increment keeps the caller match');

tie my %tied, 'ElementIncrementTiedHash';
$tied{x} = 1;
$tied{y} = 1;
'outer' =~ /(outer)/;
is(ElementIncrementCounter::tick(\%tied), 4, 'tied element increment fetches and stores');
is($1, 'outer', 'tied FETCH and STORE keep the caller match');

my $counter = bless { x => bless({ n => 1 }, 'ElementIncrementOverload'),
                      y => bless({ n => 2 }, 'ElementIncrementOverload') },
                  'ElementIncrementCounter';
'outer' =~ /(outer)/;
is($counter->tick, 5, 'overloaded increment is invoked');
is($1, 'outer', 'overloaded increment keeps the caller match');

sub inner_match { 'inner' =~ /(inner)/; $1 }
'outer' =~ /(outer)/;
is(inner_match(), 'inner', 'a matching callee sees its own capture');
is($1, 'outer', 'a matching callee restores the caller match');

done_testing();
