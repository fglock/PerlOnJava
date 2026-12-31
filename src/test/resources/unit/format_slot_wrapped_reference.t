use strict;
use warnings;
use Scalar::Util qw(refaddr reftype weaken);
use Test::More;

format StreamerWrapped =
output
.

my $format = *StreamerWrapped{FORMAT};
my $wrapped = \*StreamerWrapped{FORMAT};
my $again = \*{$::{StreamerWrapped}}{FORMAT};
is(reftype($format), 'FORMAT', 'the format slot returns a format reference');
is(reftype($wrapped), 'REF', 'taking a reference to the slot creates a reference to a reference');
is(reftype($$wrapped), 'FORMAT', 'the inner reference still describes the format');
is(refaddr($$wrapped), refaddr($format), 'the inner reference identifies the same format');
isnt(refaddr($wrapped), refaddr($format), 'the outer scalar cell has its own identity');
isnt(refaddr($again), refaddr($wrapped), 'each reference expression creates a separate outer cell');
is(refaddr($$again), refaddr($format), 'stash syntax identifies the same inner format');
$$again = 'replacement';
is($$again, 'replacement', 'the outer scalar can be changed independently');
is(reftype(*StreamerWrapped{FORMAT}), 'FORMAT', 'changing the outer scalar leaves the actual format intact');

my ($escaped, $weak);
{
    local *TemporaryStreamerWrapped;
    eval "format TemporaryStreamerWrapped =\ntext\n.\n1;\n" or die $@;
    $escaped = \*TemporaryStreamerWrapped{FORMAT};
    $weak = $$escaped;
    weaken($weak);
}
ok(defined $weak, 'the escaped outer reference keeps the localized format alive');
is(refaddr($$escaped), refaddr($weak), 'the escaped reference still reaches the same format');
undef $escaped;
ok(!defined $weak, 'releasing the outer reference releases the format');
done_testing;
