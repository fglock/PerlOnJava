use strict;
use warnings;
use Scalar::Util qw(refaddr);
use Test::More tests => 7;

{
    package LocalXAssign;
    our ($copies, $mutations) = (0, 0);
    use overload 'x=' => sub {
        ++$mutations;
        $_[0]->[0] .= $_[1];
        return $_[0];
    }, '=' => sub {
        ++$copies;
        return bless [@{$_[0]}], ref($_[0]);
    }, fallback => 1;
}

my $value = bless ['foo'], 'LocalXAssign';
my $alias = $value;
$value x= 'bar';

is(ref($value), 'LocalXAssign', 'x= keeps the overloaded object');
is($value->[0], 'foobar', 'x= invokes the object mutator and retains its change');
is($alias->[0], 'foo', 'x= mutates the copied object when the source is shared');
isnt(refaddr($value), refaddr($alias), 'x= assigns the mutator return value');
is($LocalXAssign::copies, 1, 'x= calls the overloaded copy constructor');
is($LocalXAssign::mutations, 1, 'x= calls the mutator once');

my $plain = 'a';
$plain x= 3;
is($plain, 'aaa', 'x= without an overload repeats a scalar');
