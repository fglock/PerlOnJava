use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken refaddr);

my (@holders, %holders, $weak);
{
    local *TemporaryAggregateFormat;
    eval "format TemporaryAggregateFormat =\ntext\n.\n1;\n" or die $@;
    push @holders, \*TemporaryAggregateFormat{FORMAT};
    $holders{format} = \*TemporaryAggregateFormat{FORMAT};
    $weak = *TemporaryAggregateFormat{FORMAT};
    weaken($weak);
}
ok(defined $weak, 'wrapped formats escape through an array and a hash');
is(refaddr(${ $holders[0] }), refaddr($weak), 'the array holder retains the original format');
is(refaddr(${ $holders{format} }), refaddr($weak), 'the hash holder retains the original format');
${ $holders[0] } = 'replacement';
ok(defined $weak, 'overwriting one wrapper keeps the other wrapper live');
delete $holders{format};
ok(!defined $weak, 'deleting the final wrapper releases the format');
is(${ $holders[0] }, 'replacement', 'overwriting a wrapper writes only its scalar');
done_testing;
