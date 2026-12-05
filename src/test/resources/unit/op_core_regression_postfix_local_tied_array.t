use strict;
use warnings;
use feature 'postderef';
use Test::More tests => 8;

my @refs = ([], 2, [3, 4, 5]);
is($refs[2]->@[0], 3, 'postfix array slice through an indexed reference');
is([1 .. 10]->$#*, 9, 'postfix array last index through an array constructor');

our $rt131627 = 1;
my @indexed = (10 .. 12);
{
    no strict qw(refs vars);
    is($indexed[qw(rt131627)->$*], 11,
        'postfix scalar dereference of a list expression in an index');
}

my $root = [{ foo => [{ c => 15 }] }];
{
    is(local +($root // 0)->[0]{foo}[0]{c} = 25,
        25, 'local multideref assignment returns its value');
    is($root->[0]{foo}[0]{c}, 25, 'local multideref writes through an expression');
}
is($root->[0]{foo}[0]{c}, 15, 'local multideref restores the original value');

my $set;
{
    package ArrayProxy;
    sub TIEARRAY { bless [ $_[1] ] }
    sub STORE { $_[0][0]->[$_[1]] = $_[2]; $set = 1 }
    sub FETCH { $_[0][0]->[$_[1]] }
    sub CLEAR { @{$_[0][0]} = () }
    sub EXTEND {}
}
my @base = ('a', 'b');
my @real = @base;
my @proxy;
my $temp;
tie @proxy, 'ArrayProxy', \@real;
@proxy[0, 1] = @real[1, 0];
@real = @base;
@real[0, 1] = @proxy[1, 0];
@real = @base;
@proxy[0, 1] = @proxy[1, 0];
@real = @base;
($temp, @real) = @proxy[1, 0];
@real = @base;
($temp, @proxy) = @real[1, 0];
@real = @base;
($temp, @proxy) = @proxy[1, 0];
$set = 0;
my $orig;
($proxy[0], $orig) = (1, $set);
is($orig, 0, 'tied array assignment does not call optional EXISTS');
is($real[0], 1, 'tied array assignment stores the new value');
