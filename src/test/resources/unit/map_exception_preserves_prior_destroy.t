use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

{
    package MapChild;
    our @DESTROYED;
    sub new { bless { name => $_[1] }, $_[0] }
    sub DESTROY { push @DESTROYED, $_[0]->{name} }
}

{
    package MapParent;
    our @DESTROYED;
    sub new { bless { id => $_[1], cache => {} }, $_[0] }
    sub DESTROY { push @DESTROYED, $_[0]->{id} }
}

sub helper_that_dies {
    die "boom\n";
}

{
    my @items = (1, 2);
    my $w_first;
    my $w_child;
    {
        my ($first, $second) = map {
            my $obj = MapParent->new("p$_");
            if ($_ == 2) {
                eval { helper_that_dies() };
            }
            $obj;
        } @items;

        is_deeply(\@MapParent::DESTROYED, [],
            'earlier map result is not destroyed when later iteration catches die in eval');

        $w_first = $first;
        weaken($w_first);
        ok(defined $w_first, 'first map result is still alive after map returns');

        my $child = MapChild->new('c1');
        $w_child = $child;
        weaken($w_child);
        $first->{cache}{child} = $child;
    }

    is_deeply([sort @MapParent::DESTROYED], ['p1', 'p2'],
        'both map results are destroyed when lexical scope exits');
    ok(!defined $w_first, 'weak ref to first map result is cleared after scope exit');
    is_deeply(\@MapChild::DESTROYED, ['c1'],
        'child stored in first map result is destroyed when parent is released');
    ok(!defined $w_child, 'weak ref to child is cleared after scope exit');
}

done_testing();
