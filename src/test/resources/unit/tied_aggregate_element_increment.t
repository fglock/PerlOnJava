use strict;
use warnings;
use Test::More tests => 6;

{
    package Local::TiedHash;
    sub TIEHASH { bless { value => 1 }, shift }
    sub FETCH { $_[0]->{value} }
    sub STORE { $_[0]->{value} = $_[2] }

    package Local::TiedArray;
    sub TIEARRAY { bless { values => [1] }, shift }
    sub FETCH { $_[0]->{values}[$_[1]] }
    sub STORE { $_[0]->{values}[$_[1]] = $_[2] }
    sub FETCHSIZE { scalar @{$_[0]->{values}} }
}

tie my %hash, 'Local::TiedHash';
is($hash{value}++, 1, 'post-increment of a tied hash element returns its old value');
is($hash{value}, 2, 'post-increment stores the updated tied hash value');
is(++$hash{value}, 3, 'pre-increment stores and returns the updated tied hash value');

tie my @array, 'Local::TiedArray';
is($array[0]++, 1, 'post-increment of a tied array element returns its old value');
is($array[0], 2, 'post-increment stores the updated tied array value');
is(++$array[0], 3, 'pre-increment works without requiring an EXISTS method');
