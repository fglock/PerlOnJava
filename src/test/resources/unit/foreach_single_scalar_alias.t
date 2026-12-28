use strict;
use warnings;
use Scalar::Util qw(refaddr);
use Test::More;

my %config = (value => 1);
my $source = \$config{value};
my @aliases;
for (1 .. 256) {
    for ($config{value}) {
        push @aliases, \$_;
        ++$_;
    }
}
is($config{value}, 257, 'repeated singleton loops update the original hash element');
is_deeply([grep { refaddr($_) != refaddr($source) } @aliases], [],
    'every retained foreach alias identifies the original cell');
${$aliases[0]} = 5;
is($config{value}, 5, 'an alias retained after the loop remains writable');

my @sparse;
for ($sparse[3]) {
    $_ = 'assigned';
}
is($sparse[3], 'assigned', 'a singleton array element can be vivified and assigned');

{
    package ForeachSingleScalarTie;
    sub TIEHASH { bless { value => 7 }, shift }
    sub FETCH { $_[0]->{$_[1]} }
    sub STORE { $_[0]->{$_[1]} = $_[2] }
}
tie my %tied, 'ForeachSingleScalarTie';
for ($tied{value}) {
    $_ += 3;
}
is($tied{value}, 10, 'a tied hash singleton retains its FETCH and STORE proxy');

my $referent = [1];
for ($referent) {
    push @$_, 2;
}
is_deeply($referent, [1, 2], 'a singleton reference retains its referent');

my $error;
for (17) {
    eval { $_ = 18 };
    $error = $@;
}
like($error, qr/Modification of a read-only value/, 'a singleton literal remains readonly');

done_testing;
