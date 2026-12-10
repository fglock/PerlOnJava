use strict;
use warnings;
use Test::More tests => 9;

sub capture_args { return \@_ }
my $source = 4;
my $captured = capture_args($source);
$captured->[0] = 7;
is($source, 7, 'an escaped argument slot aliases the caller variable');
$source = 9;
is($captured->[0], 9, 'the escaped slot observes later caller writes');
my $temporary = capture_args(12);
eval { $temporary->[0] = 13 };
like($@, qr/Modification of a read-only value/, 'an escaped literal argument remains read-only');
my $second = capture_args(21);
is($temporary->[0], 12, 'a later call does not reuse an escaped argument array');
is($second->[0], 21, 'a later argument array has its own values');
sub capture_shifted_args { my $args = \@_; shift @_; push @_, 'added'; return $args }
my ($first_value, $second_value) = (1, 2);
my $shifted = capture_shifted_args($first_value, $second_value);
is_deeply($shifted, [2, 'added'], 'an escaped argument array preserves structural changes');
$shifted->[0] = 3;
is($second_value, 3, 'the remaining argument retains its caller alias after shift');

our @destroyed;
{ package EscapedArgumentChild; sub DESTROY { push @main::destroyed, $_[0]{id} } }
my $object = bless { id => 4 }, 'EscapedArgumentChild';
my $object_args = capture_args($object);
undef $object;
is_deeply(\@destroyed, [4], 'an aliased caller slot observes its later undef');
undef $object_args;
is_deeply(\@destroyed, [4], 'releasing the escaped array does not destroy the object twice');
