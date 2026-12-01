use strict;
use warnings;
use Test::More;
{
 package main::my_multi;
 BEGIN { eval q{package main; use subs 'my_multi'}; die $@ if $@ }
 INIT { *main::my_multi = sub { 32 } }
}
cmp_ok my_multi(2, 5), '==', 32, 'generated sub package block';
done_testing;
