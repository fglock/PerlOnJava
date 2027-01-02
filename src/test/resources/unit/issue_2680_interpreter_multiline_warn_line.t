use strict;
use warnings;
use Test::More;

sub f { 1 }

my @warnings;
local $SIG{__WARN__} = sub { push @warnings, @_ };

my $line1 = __LINE__ + 1;
f(1,
  warn("w-marker"),
  3);

my $line2 = __LINE__ + 1;
my $x = 1 +
  warn("w-marker2");

is(scalar @warnings, 2, "captured two warnings");
like($warnings[0], qr/^w-marker at \Q$0\E line $line1\./, "multi-line call reports statement start line");
like($warnings[1], qr/^w-marker2 at \Q$0\E line $line2\./, "multi-line assignment reports statement start line");

done_testing();
