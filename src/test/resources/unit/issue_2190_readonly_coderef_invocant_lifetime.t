use strict;
use warnings;
use Test::More;
use Scalar::Util qw(blessed);

my $core_bless = \&CORE::bless;
our $_bless = sub {
    blessed($_[0]) and return shift->bless(@_);
    goto &$core_bless;
};
Internals::SvREADONLY($_bless, 1);

my $object = []->$_bless('Issue2190::Temporary');
is(ref($object), 'Issue2190::Temporary',
    'read-only coderef method retains a temporary invocant through nested calls');

done_testing;
