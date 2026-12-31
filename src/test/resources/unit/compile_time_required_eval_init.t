use strict;
use warnings;
use Test::More;
use lib 'src/test/resources/unit/lib';
use PhaseInitFixture::Deferred ();

is_deeply(\@PhaseInitFixture::Deferred::events, ['load:START', 'init:INIT:1'],
    'a compile-time require can register a deferred INIT in a string eval');

my $before_runtime_load = @PhaseInitFixture::Deferred::events;
delete $INC{'PhaseInitFixture/Deferred.pm'};
require PhaseInitFixture::Deferred;
my @runtime_events = @PhaseInitFixture::Deferred::events[$before_runtime_load .. $#PhaseInitFixture::Deferred::events];
is_deeply(\@runtime_events, ['load:RUN'],
    'a runtime require cannot register an already elapsed INIT');

my $late = eval q{
    no warnings;
    sub INIT { push @PhaseInitFixture::Deferred::events, 'late init' }
    1;
};
is($late, 1, 'a direct runtime eval still compiles');
is($PhaseInitFixture::Deferred::events[-1], 'load:RUN', 'the late INIT did not run');

done_testing();
