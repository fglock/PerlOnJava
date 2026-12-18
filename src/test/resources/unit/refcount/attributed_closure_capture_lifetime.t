use strict;
use warnings;
use Scalar::Util qw(weaken);
use Test::More tests => 7;

our @destroyed;
{ package AttributeCaptureProbe; sub DESTROY { push @main::destroyed, $_[0]{id} } }
{ package AttributeCaptureClass;
  sub MODIFY_CODE_ATTRIBUTES { return }
  sub make {
      my ($id) = @_;
      my $object = bless { id => $id }, 'AttributeCaptureProbe';
      return (sub : PreservePrototype { $object }, $object);
  }
}

my ($first, $first_weak) = AttributeCaptureClass::make(1);
my ($second, $second_weak) = AttributeCaptureClass::make(2);
weaken($first_weak);
weaken($second_weak);
ok(defined($first_weak) && defined($second_weak), 'closures retain their own captures');
is($first->()->{id}, 1, 'first closure retains its own captured value');
is($second->()->{id}, 2, 'second closure retains its own captured value');
undef $first;
ok(!defined($first_weak), 'first capture is released with its closure');
ok(defined($second_weak), 'second capture remains alive');
undef $second;
ok(!defined($second_weak), 'second capture is released with its closure');
is_deeply([sort @destroyed], [1, 2], 'each captured object is destroyed once');
