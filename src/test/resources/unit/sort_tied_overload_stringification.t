use strict;
use warnings;
use Test::More tests => 3;
{
    package SortStringFixture;
    our ($cmp, $str) = (0, 0);
    use overload 'cmp' => sub { ++$cmp; $_[0]{v} cmp $_[1]{v} }, '""' => sub { ++$str; $_[0]{v} };
    sub TIEHASH { bless { p => bless({v => 2}, __PACKAGE__), q => bless({v => 1}, __PACKAGE__) }, __PACKAGE__ }
    sub FETCH { $_[0]{$_[1]} }
}
tie my %h, 'SortStringFixture';
my @sorted = sort @h{qw(p q)};
is($SortStringFixture::cmp, 1, 'sort invokes overloaded comparison once');
is("@sorted", '1 2', 'interpolation stringifies sorted tied values');
is($SortStringFixture::str, 2, 'each value is stringified once');
