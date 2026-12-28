use strict;
use warnings;
use Scalar::Util qw(refaddr);
use Test::More;

our %entries = (outer => 'original');
my $outside = \%entries;
my $saved;
my $local;
{
    local *entries;
    $entries{inner} = 'localized';
    $local = \%entries;
    my $copy = *entries;
    is(refaddr(*{$copy}{HASH}), refaddr($local),
        'a copied localized glob captures its active named hash slot');
    is_deeply(*{$copy}{HASH}, {inner => 'localized'},
        'copied hash access sees the populated local hash');
    my $copied_again = $copy;
    is(refaddr(*{$copied_again}{HASH}), refaddr($local),
        'copying the glob value again retains the same hash identity');
    $saved = $copy;
}
is(refaddr(*entries{HASH}), refaddr($outside), 'scope exit restores the named outer hash');
is(refaddr(*{$saved}{HASH}), refaddr($local), 'the saved glob still refers to the local hash');
is_deeply(*{$saved}{HASH}, {inner => 'localized'}, 'the saved hash retains its local values');
is_deeply($outside, {outer => 'original'}, 'the original hash was not modified');

done_testing;
