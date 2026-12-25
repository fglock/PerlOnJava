use strict;
use warnings;
use Test::More tests => 6;

{
    package LocalSavedCV;
    sub target { return 'original' }
}

my $original = \&LocalSavedCV::target;
{
    no warnings 'redefine';
    local *LocalSavedCV::target = sub {
        return 'nested wrapper' if $_[0];
        return 'wrapper:' . $original->(1);
    };
    is(LocalSavedCV::target(), 'wrapper:original', 'the wrapper calls its saved original body');
    is($original->(1), 'original', 'a saved CODE value keeps its original body');
    my $localized = \&LocalSavedCV::target;
    is($localized->(1), 'nested wrapper', 'a fresh reference sees the localized binding');
    {
        local *LocalSavedCV::target = sub { 'inner' };
        is(LocalSavedCV::target(), 'inner', 'a direct call sees an inner localized binding');
        is($localized->(1), 'nested wrapper', 'the saved outer-local CODE value keeps its body');
    }
}
is(LocalSavedCV::target(), 'original', 'the named call is restored when local leaves scope');
