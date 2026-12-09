use strict;
use warnings;
use Test::More tests => 6;

{
    package MethodArgumentBox;
    sub increment { ++$_[1]; return $_[1] }
    sub reference { return \$_[1] }
    sub fail { $_[1] = 12; die "method failed\n" }
}
{
    package MethodArgumentTie;
    sub TIESCALAR { bless { value => $_[1] }, $_[0] }
    sub FETCH { $_[0]{value} }
    sub STORE { $_[0]{value} = $_[1] }
}
my $object = bless {}, 'MethodArgumentBox';
my $argument = 4;
is($object->increment($argument), 5, 'method sees its updated argument');
is($argument, 5, 'method argument aliases the caller scalar');
my $reference = $object->reference($argument);
$$reference = 9;
is($argument, 9, 'a returned reference keeps the caller scalar alias');
my $ok = eval { $object->fail($argument); 1 };
ok(!$ok && $@ =~ /method failed/, 'a failing method propagates its exception');
is($argument, 12, 'argument updates survive a failing call');
tie my $tied, 'MethodArgumentTie', 20;
$object->increment($tied);
is($tied, 21, 'a tied argument is updated through its alias');
