use strict;
use warnings;
use Scalar::Util qw(isweak refaddr reftype weaken);
use Test::More;

my @destroyed;
sub FormatReferenceLifetime::DESTROY { push @destroyed, 'format' }

format Lifetime =
First
.
format Replacement =
Second
.

my $held = bless *Lifetime{FORMAT}, 'FormatReferenceLifetime';
is(reftype($held), 'FORMAT', 'a held format has FORMAT referent type');
is(ref(\$held), 'REF', 'a scalar containing a format holds a reference');
is(reftype(\$held), 'REF', 'Scalar::Util also sees the outer reference type');
my $weak = $held;
weaken($weak);
ok(isweak($weak), 'a FORMAT reference can be weakened');
*Lifetime = *Replacement{FORMAT};
is(refaddr(*Lifetime{FORMAT}), refaddr(*Replacement{FORMAT}), 'named overwrite selects the replacement');
is_deeply(\@destroyed, [], 'a direct reference keeps the overwritten format alive');
is(ref($weak), 'FormatReferenceLifetime', 'the weak reference is usable while the direct reference owns it');
undef $held;
is_deeply(\@destroyed, ['format'], 'the displaced format is destroyed once its final owner leaves');
ok(!defined $weak, 'its weak reference is cleared after destruction');

done_testing;
