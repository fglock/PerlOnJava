use strict;
use warnings;
no warnings "once";
use Test::More;
use File::Temp qw(tempdir);
use Scalar::Util qw(weaken isweak);

# Many weaken() calls on live blessed references while a required module
# initializes must stay cheap and keep weak-reference semantics.
my $dir = tempdir(CLEANUP => 1);
open my $fh, '>', "$dir/WeakInit.pm" or die $!;
print {$fh} <<'PM';
package WeakInit;
use strict; use warnings;
use Scalar::Util qw(weaken);
our (@LIVE, @WEAK, $DESTROYED);
$DESTROYED = 0;
sub DESTROY { $DESTROYED++ }
for my $i (1 .. 20000) {
    my $obj = bless { i => $i }, __PACKAGE__;
    push @LIVE, $obj;
    my $copy = $obj;
    weaken($copy);
    push @WEAK, $copy;
    weaken($WEAK[-1]) ;
}
1;
PM
close $fh;

unshift @INC, $dir;
require WeakInit;

is(scalar(@WeakInit::LIVE), 20000, 'strong owners created during module init');
is(scalar(grep { defined } @WeakInit::WEAK), 20000, 'weak refs stay defined while strong owners live');
ok(isweak($WeakInit::WEAK[0]) && isweak($WeakInit::WEAK[-1]), 'weak refs remain weak');

@WeakInit::LIVE = ();
is(scalar(grep { defined } @WeakInit::WEAK), 0, 'weak refs clear once the last strong owner is gone');
is($WeakInit::DESTROYED, 20000, 'every object destroyed exactly once');

# Outside module initialization, weakening the only reference destroys at once.
my $gone = 0;
{ package Local::Once; sub DESTROY { $gone++ } }
my $only = bless {}, 'Local::Once';
weaken($only);
is($gone, 1, 'weakening the sole reference outside module init destroys the object');
ok(!defined $only, 'sole weak reference becomes undef');

done_testing;
