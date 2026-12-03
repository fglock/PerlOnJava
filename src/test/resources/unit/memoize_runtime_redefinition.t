use strict;
use warnings;
use Test::More tests => 7;
use Memoize qw(memoize flush_cache unmemoize);

our $memoized_value = 10;
sub memoized_value { $memoized_value }

my $original = \&memoized_value;
my $wrapper = memoize('memoized_value');
isnt(\&memoized_value, $original, 'memoize replaces the visible CODE slot');
is(\&memoized_value, $wrapper, 'the visible CODE slot is the memoized wrapper');
is(memoized_value(), 10, 'the installed wrapper runs');

$memoized_value = 20;
flush_cache('memoized_value');
is(memoized_value(), 20, 'flush_cache resolves the installed wrapper by name');
$memoized_value = 30;
flush_cache(\&memoized_value);
is(memoized_value(), 30, 'flush_cache resolves the installed wrapper by coderef');
is(unmemoize('memoized_value'), $original, 'unmemoize resolves the installed wrapper by name');
is(\&memoized_value, $original, 'unmemoize restores the original CODE slot');
