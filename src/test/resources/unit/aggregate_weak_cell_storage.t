use strict;
use warnings;
use Scalar::Util qw(isweak weaken);
use Test::More;

my @items = ('first', 'second');
my $weak_array = \$items[0];
my $weak_tail = \$items[1];
weaken($weak_array);
weaken($weak_tail);
ok(isweak($weak_array), 'array storage keeps its weak cell alive');
is(shift @items, 'first', 'shifting the array returns the owner value');
ok(!defined $weak_array, 'removing the sole array slot clears the weak cell');
ok(isweak($weak_tail), 'shifting another element does not clear a moved cell');
is(defined($weak_tail) ? $$weak_tail : undef, 'second', 'the moved cell still has its original value');

my %items = (first => 'stored');
my $strong = \$items{first};
my $weak_hash = $strong;
weaken($weak_hash);
undef $strong;
ok(isweak($weak_hash), 'dropping a strong reference leaves the hash slot owner');
is(delete $items{first}, 'stored', 'deleting the hash slot returns its value');
ok(!defined $weak_hash, 'removing the sole hash slot clears the weak cell');

my ($retained, $weak_last);
{
    my @retained = ('retained');
    $retained = \$retained[0];
    $weak_last = $retained;
    weaken($weak_last);
}
ok(isweak($weak_last), 'a strong reference keeps the cell after aggregate scope exit');
is($$retained, 'retained', 'the escaped cell keeps its value');
undef $retained;
ok(!defined $weak_last, 'releasing the last strong reference clears the escaped cell');

my $scope_weak;
{
    my %scoped = (only => 'local');
    $scope_weak = \$scoped{only};
    weaken($scope_weak);
    ok(isweak($scope_weak), 'a weak hash cell is alive inside the owning scope');
}
ok(!defined $scope_weak, 'leaving the owning hash scope clears the weak cell');

done_testing;
