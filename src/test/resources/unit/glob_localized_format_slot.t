use strict;
use warnings;
use B ();
use B::Deparse ();
use Scalar::Util qw(refaddr);
use Test::More;

format LocalizedFormat =
Outer
.
my $outer = *LocalizedFormat{FORMAT};
my $deparser = B::Deparse->new;
my $saved;
{
    local *LocalizedFormat;
    ok(!defined *LocalizedFormat{FORMAT}, 'localized format slot is initially absent');
    eval <<'CODE';
format LocalizedFormat =
Inner
.
1;
CODE
    is($@, '', 'the localized format can be defined without conflict');
    my $inner = *LocalizedFormat{FORMAT};
    isnt(refaddr($inner), refaddr($outer), 'the localized format has separate identity');
    like($deparser->indent($deparser->deparse_format(B::svref_2object($inner))),
        qr/^Inner$/m, 'deparse the localized format through its own format slot');
    $saved = $inner;
    {
        local *LocalizedFormat;
        ok(!defined *LocalizedFormat{FORMAT}, 'a nested localization starts with an empty slot');
    }
    is(refaddr(*LocalizedFormat{FORMAT}), refaddr($inner),
        'the nested localization restores the enclosing format');
}
my $restored = *LocalizedFormat{FORMAT};
is(refaddr($restored), refaddr($outer), 'restore the original format identity');
like($deparser->indent($deparser->deparse_format(B::svref_2object($restored))),
    qr/^Outer$/m, 'deparse the restored format');
like($deparser->indent($deparser->deparse_format(B::svref_2object($saved))),
    qr/^Inner$/m, 'a retained localized format remains usable after restoration');

{
    local *TemporaryFormat;
    eval <<'CODE';
format TemporaryFormat =
Temporary
.
1;
CODE
    is($@, '', 'define a format in a localized glob that had no outer format');
    ok(defined *TemporaryFormat{FORMAT}, 'the temporary format is present inside the scope');
}
ok(!defined *TemporaryFormat{FORMAT}, 'restoration preserves an originally absent format slot');

done_testing;
