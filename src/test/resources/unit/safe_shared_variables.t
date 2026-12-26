use strict;
use warnings;
use Safe;
use Test::More;

{
    package SafeSharedVariableProbe;
    our $context = { alternative => 'yes' };
    our @values = ('first', 'second');
    our %lookup = (answer => 42);
    our $from_source = 'shared-from-source';

    our $COMPARTMENT;
    BEGIN {
        $COMPARTMENT = Safe->new;
        $COMPARTMENT->share('$context', '@values', '%lookup');
        $COMPARTMENT->share_from(__PACKAGE__, ['$from_source']);
    }

    sub check {
        return (
            $COMPARTMENT->reval('$context->{alternative}'),
            $COMPARTMENT->reval('$values[1]'),
            $COMPARTMENT->reval('$lookup{answer}'),
            $COMPARTMENT->reval('$from_source'),
        );
    }
}

my @shared = SafeSharedVariableProbe::check();
is_deeply(\@shared, ['yes', 'second', 42, 'shared-from-source'],
    'Safe::share and share_from expose only requested variables');

{
    package SafeUnsharedVariableProbe;
    our $hidden = 'not shared';
    our $COMPARTMENT = Safe->new;

    sub read_hidden {
        return $COMPARTMENT->reval('$hidden');
    }
}

my $unshared = SafeUnsharedVariableProbe::read_hidden();
ok(!defined($unshared), 'unshared package variable is not visible in compartment');

done_testing();
