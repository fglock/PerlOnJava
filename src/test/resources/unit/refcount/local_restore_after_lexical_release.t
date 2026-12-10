use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

{ package LocalRelease::Dying; sub DESTROY { die "destructor failed\n" } }

# A lexical declared after `local` is released first, so a warning raised by
# its DESTROY reaches the localized handler.
my ($weak, $warnings);
{
    local $SIG{__WARN__} = sub { $warnings .= $_[0] };
    my $object = bless {}, 'LocalRelease::Dying';
    $weak = $object;
    weaken($weak);
    my $reader = sub { $object };
    $reader->();
}
is($warnings, "\t(in cleanup) destructor failed\n",
    'handler localized before the lexical still sees its release warning');
ok(!defined $weak, 'weak reference cleared after release');

done_testing;
