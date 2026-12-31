use strict;
use warnings;
use Test::More;

{
    my $r = [100, 200, 300];
    ok(exists(${$r}[2]), 'exists(${$r}[2]) is true before delete');
    my $deleted = delete(${$r}[2]);
    is($deleted, 300, 'delete(${$r}[2]) returns deleted element');
    ok(!exists(${$r}[2]), 'exists(${$r}[2]) is false after delete');
    is(scalar(@$r), 2, 'trailing delete shrinks array');
}

{
    my $r = [10, 20, 30];
    my $deleted = delete ${$r}[1];
    is($deleted, 20, 'delete ${$r}[1] returns middle element');
    ok(!exists(${$r}[1]), 'exists(${$r}[1]) is false after middle delete');
    ok(exists(${$r}[2]), 'exists(${$r}[2]) remains true');
}

{
    my $r = [100, 200];
    ok(!exists(${$r}[2]), 'exists(${$r}[2]) is false for out-of-range index');
}

{
    my $obj = bless { foo => ['a', 'b', 'c'] }, 'LocalHolder';
    sub LocalHolder::foo { return $_[0]->{foo} }

    ok(exists(${$obj->foo}[2]), 'exists(${$obj->foo}[2]) is true');
    is(delete(${$obj->foo}[2]), 'c', 'delete(${$obj->foo}[2]) returns c');
    ok(!exists(${$obj->foo}[2]), 'exists(${$obj->foo}[2]) is false after delete');
}

{
    my $r = ['x', 'y', 'z'];
    {
        my $loc = delete local ${$r}[1];
        is($loc, 'y', 'delete local ${$r}[1] returns y');
        ok(!exists(${$r}[1]), 'element 1 does not exist inside local scope');
    }
    ok(exists(${$r}[1]), 'element 1 restored after local scope');
    is(${$r}[1], 'y', 'element 1 value restored after local scope');
}

done_testing();
