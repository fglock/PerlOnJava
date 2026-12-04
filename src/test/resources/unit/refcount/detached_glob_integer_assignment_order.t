use strict;
use warnings;
use Test::More;

our $detached;
our @observed;

{
    package DetachedGlobIntegerAssignment::Probe;
    sub DESTROY {
        push @main::observed, defined($main::detached) ? 'defined' : 'undef';
    }
}

my $object = bless {}, 'DetachedGlobIntegerAssignment::Probe';
{
    no strict 'refs';
    ${'DetachedGlobIntegerAssignment::value'} = $object;
}
undef $object;
$detached = delete $DetachedGlobIntegerAssignment::{value};
my $integer = 42;
$detached = $integer;
is_deeply(\@observed, ['defined'], 'integer assignment releases glob components before replacement');
is($detached, 42, 'integer assignment installs the new value');

$object = bless {}, 'DetachedGlobIntegerAssignment::Probe';
{
    no strict 'refs';
    ${'DetachedGlobIntegerAssignment::value'} = $object;
}
undef $object;
$detached = delete $DetachedGlobIntegerAssignment::{value};
$detached = 1 | 2;
is_deeply(\@observed, ['defined', 'defined'], 'integer expression releases glob components before replacement');
is($detached, 3, 'integer expression installs the new value');

done_testing;
