use strict;
use warnings;
use Test::More;

{
    package Issue2645::M;
    sub A { return 'M::A(' . join(',', @_) . ')' }
}

{
    package Issue2645::P;
    sub A { return 'P::A(' . join(',', @_) . ')' }
    ::is(eval('A Issue2645::M::'), 'M::A(Issue2645::M)',
        'indirect call with loaded trailing :: package beats local sub');
    ::is($@, '', 'no eval error for loaded trailing :: package');

    ::is(eval('A Issue2645::Q:: (1, 2)'), undef,
        'indirect call with unloaded trailing :: package and args dispatches as method call');
    ::like($@, qr/Can't locate object method "A" via package "Issue2645::Q"/,
        'unloaded trailing :: package reports missing method on Issue2645::Q, not local sub');

    ::is(eval('A Issue2645::Q::'), undef,
        'indirect call with unloaded trailing :: package without args dispatches as method call');
    ::like($@, qr/Can't locate object method "A" via package "Issue2645::Q"/,
        'unloaded trailing :: package without args reports missing method on Issue2645::Q');
}

done_testing();
