use strict;
use warnings;
use Test::More;

our @events;

my $result = eval q{
    sub INIT { push @events, 'init' }
    1;
};

is($@, '', 'runtime eval with a named INIT sub compiles');
is($result, 1, 'runtime eval returns its final value');
is_deeply(\@events, [], 'runtime eval does not run its named INIT sub immediately');

done_testing();
