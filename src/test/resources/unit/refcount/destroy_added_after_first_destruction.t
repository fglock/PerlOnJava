use strict;
use warnings;
use Test::More;

# Destroying objects of a class without DESTROY must not hide a DESTROY,
# AUTOLOAD or parent class added afterwards.

my @log;

{ package NoDestroyYet; sub new { bless {}, shift } }
{ package Parent;        sub DESTROY { push @log, 'parent:' . ref $_[0] } }
{ package LateChild;     sub new { bless {}, shift } }
{ package LateAutoload;  sub new { bless {}, shift } }

for (1 .. 3) { my $o = NoDestroyYet->new }
is(scalar(@log), 0, 'class without DESTROY destroys silently');

{ no strict 'refs'; *{'NoDestroyYet::DESTROY'} = sub { push @log, 'glob' }; }
{ my $o = NoDestroyYet->new }
is_deeply(\@log, ['glob'], 'DESTROY installed by glob assignment runs');

@log = ();
{ no warnings 'redefine'; eval q{ sub NoDestroyYet::DESTROY { push @log, 'eval' } 1 } or die $@; }
{ my $o = NoDestroyYet->new }
is_deeply(\@log, ['eval'], 'DESTROY redefined by string eval runs');

@log = ();
{ my $o = LateChild->new }
is(scalar(@log), 0, 'class without parent destroys silently');
@LateChild::ISA = ('Parent');
{ my $o = LateChild->new }
is_deeply(\@log, ['parent:LateChild'], 'DESTROY inherited after @ISA change runs');

@log = ();
{ my $o = LateAutoload->new }
is(scalar(@log), 0, 'class without AUTOLOAD destroys silently');
eval q{
    package LateAutoload;
    our $AUTOLOAD;
    sub AUTOLOAD { push @log, $AUTOLOAD }
    1;
} or die $@;
{ my $o = LateAutoload->new }
is_deeply(\@log, ['LateAutoload::DESTROY'], 'AUTOLOAD added later receives DESTROY');

done_testing();
