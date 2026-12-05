use strict;
use warnings;
use Test::More tests => 6;

my $override;
BEGIN {
    $override = sub { CORE::bless($_[0], $_[1]) };
    *CORE::GLOBAL::bless = sub { goto $override };
}

my @values = ({});
my $array_result = eval { CORE::bless($values[0], 'BlessArrayElement') };
is(ref($array_result), 'BlessArrayElement', 'bless returns the blessed array element');
is(ref($values[0]), 'BlessArrayElement', 'bless updates the array element referent');

my $argument = {};
my $argument_result = eval { bless($argument, 'BlessAliasedArgument') };
is(ref($argument_result), 'BlessAliasedArgument', 'the bless override returns the blessed argument');
is(ref($argument), 'BlessAliasedArgument', 'the bless override updates the caller referent');

my @empty;
eval { CORE::bless($empty[2], 'BlessMissingElement') };
like($@, qr/Can't bless non-reference value/, 'bless rejects a missing array element');
is(scalar @empty, 0, 'bless leaves a missing array element absent');
