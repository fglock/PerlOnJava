use strict;
use warnings;
use Scalar::Util qw(refaddr);
use Symbol qw(gensym);
use Test::More;

my $glob = gensym();
my $name = *{$glob}{NAME};
ok(!exists $Symbol::{$name}, 'the generated glob starts outside the package stash');
ok(!defined *{$glob}{ARRAY} && !defined *{$glob}{HASH},
    'reading an unused generated glob does not materialize aggregate slots');
ok(!defined *{$glob}{ARRAY} && !defined *{$glob}{HASH},
    'a second slot inspection also leaves both slots absent');

my @array = qw(first second);
*{$glob} = \@array;
is(refaddr(*{$glob}{ARRAY}), refaddr(\@array), 'a generated glob can alias an assigned array');
ok(!defined *{$glob}{HASH}, 'assigning the array leaves the hash slot absent');

my %hash = (first => 'stored');
*{$glob} = \%hash;
is(refaddr(*{$glob}{HASH}), refaddr(\%hash), 'a generated glob can alias an assigned hash');
is(refaddr(*{$glob}{ARRAY}), refaddr(\@array), 'assigning the hash preserves the array slot');

my $copy = *{$glob};
is(refaddr(*{$copy}{ARRAY}), refaddr(\@array), 'a copied generated glob keeps the array identity');
is(refaddr(*{$copy}{HASH}), refaddr(\%hash), 'a copied generated glob keeps the hash identity');

my $blessed_array = bless ['object'], 'GeneratedArraySlot';
*{$glob} = $blessed_array;
is(refaddr(*{$glob}{ARRAY}), refaddr($blessed_array),
    'a generated glob can alias a blessed array');
ok(!exists $Symbol::{$name}, 'assigning aggregate slots does not recreate a stash entry');

our $destroyed = 0;
sub GeneratedArrayElement::DESTROY { $destroyed++ }

sub generated_glob_with_array {
    my $generated = gensym();
    my @items = (bless {}, 'GeneratedArrayElement');
    *{$generated} = \@items;
    return $generated;
}

my $escaped = generated_glob_with_array();
is($destroyed, 0, 'returning the generated glob keeps its array elements alive');
is(ref(*{$escaped}{ARRAY}->[0]), 'GeneratedArrayElement',
    'the returned generated glob still refers to the assigned array');
*{$escaped} = \@array;
is($destroyed, 1, 'replacing the array releases its former elements once');
my $last = generated_glob_with_array();
is($destroyed, 1, 'a generated glob keeps its own escaped array until released');
undef $last;
is($destroyed, 2, 'releasing the last glob reference releases its array');

my $original = generated_glob_with_array();
my $saved_glob = *{$original};
undef $original;
is($destroyed, 2, 'a copied generated glob still retains the assigned array');
is(ref(*{$saved_glob}{ARRAY}->[0]), 'GeneratedArrayElement',
    'the copy still sees the assigned array element');
undef $saved_glob;
is($destroyed, 3, 'dropping the last copied glob releases the array');

my $replaced = generated_glob_with_array();
my $array_alias = *{$replaced}{ARRAY};
*{$replaced} = \@array;
is($destroyed, 3, 'a direct array reference keeps the overwritten slot alive');
is(ref($array_alias->[0]), 'GeneratedArrayElement', 'the old array alias remains usable');
undef $array_alias;
is($destroyed, 4, 'releasing the last direct array reference destroys its element');

my $erased = generated_glob_with_array();
undef *{$erased};
is($destroyed, 5, 'undefining the generated glob releases its array');
ok(!defined *{$erased}{ARRAY}, 'undefining the glob leaves no array slot');

done_testing;
