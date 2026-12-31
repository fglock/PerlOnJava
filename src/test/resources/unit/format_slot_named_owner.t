use strict;
use warnings;
use B ();
use B::Deparse ();
use Scalar::Util qw(refaddr);
use Test::More;

my @destroyed;
sub FormatLifetime::DESTROY { push @destroyed, 'format' }

format Lifetime =
First
.
format Replacement =
Second
.

sub inspect_format {
    my ($glob) = @_;
    my $slot = 'FORMAT';
    my $format = *{$glob}{$slot};
    my @queue = ([\*{$glob}{$slot}]);
    my $deparse = B::Deparse->new;
    return $deparse->indent($deparse->deparse_format(B::svref_2object(${$queue[0][0]})));
}

my $original = refaddr(*Lifetime{FORMAT});
like(inspect_format(*Lifetime), qr/^First$/m, 'inspect a named FORMAT through temporary owners');
is(refaddr(*Lifetime{FORMAT}), $original, 'inspecting the format keeps the original slot');
{
    my $value = eval { bless *Lifetime{FORMAT}, 'FormatLifetime' };
    is($@, '', 'the named format survives temporary references and can be blessed');
    is(ref($value), 'FormatLifetime', 'the format has the expected blessing');
}
is_deeply(\@destroyed, [], 'dropping a direct reference does not destroy a named format');

{
    local *Lifetime;
    is_deeply(\@destroyed, [], 'a localized glob retains the displaced format');
    *Lifetime = *Replacement{FORMAT};
    is(refaddr(*Lifetime{FORMAT}), refaddr(*Replacement{FORMAT}),
        'local format assignment selects the replacement');
    {
        local *Lifetime;
        ok(!defined *Lifetime{FORMAT}, 'a nested localized format slot is empty');
    }
    is(refaddr(*Lifetime{FORMAT}), refaddr(*Replacement{FORMAT}),
        'the nested scope restores the replacement format');
}
is(refaddr(*Lifetime{FORMAT}), $original, 'restoration gives back the displaced format');
is(ref(*Lifetime{FORMAT}), 'FormatLifetime', 'the restored format is still blessed');

done_testing;
