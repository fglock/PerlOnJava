use strict;
use warnings;
use Test::More;
use B::Utils::OP qw(parent_op return_op);

my @sites;
sub capture {
    push @sites, [parent_op(0), return_op(0)];
    return 'x';
}
sub run {
    return capture() . capture();
}

is(run(), 'xx', 'both call sites executed');
is(${ $sites[0][0] }, ${ $sites[1][0] }, 'same statement shares its COP');
isnt(${ $sites[0][1] }, ${ $sites[1][1] }, 'calls on one line have distinct resume operations');
is($sites[1][1]->name, 'concat', 'second call resumes the enclosing expression');
done_testing;
