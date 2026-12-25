use strict;
use warnings;
use Test::More tests => 3;

{
    package Issue2503;
    sub cached_value {
        CORE::state $cached //= [];
        push @$cached, $_[0];
        return $cached;
    }
}

my $first = Issue2503::cached_value('first');
my $second = Issue2503::cached_value('second');
is(ref($first), 'ARRAY', 'CORE::state with //= retains an array reference');
is($first, $second, 'the method state value is shared by repeated calls');
is_deeply($first, ['first', 'second'], 'the state initializer runs once and preserves its value');
