use strict;
use warnings;
use Test::More;

# A substr proxy that outlives its expression (reference, foreach alias,
# call argument, lvalue sub) must follow later assignments to the parent.
# Plain scalar copies must not.


# Reference to substr keeps tracking the parent.
{ my $x = "abcdef"; my $r = \substr($x, 1, 2); $x = "uvwxyz"; is($$r, "vw", 'ref to substr sees parent reassignment');
  $$r = "Q"; is($x, "uQxyz", 'assign through substr ref'); }
# Negative offset ref re-evaluated.
{ my $x = "abcdef"; my $r = \substr($x, -2); $x = "123"; is($$r, "23", 'negative-offset substr ref re-evaluated'); }
# foreach alias.
{ my $x = "abcdef"; my @seen; for my $s (substr($x, 0, 3)) { $x = "XYZWVU"; push @seen, $s; $s = "-"; } is($seen[0], "XYZ", 'foreach alias sees parent change'); is($x, "-WVU", 'foreach alias assignment'); }
# Sub argument alias.
{ my $x = "abcdef"; my $f = sub { $x = "zzzzzz"; my $v = "$_[0]"; $_[0] = "Y"; $v };
  is($f->(substr($x, 2, 2)), "zz", 'sub arg alias sees parent change'); is($x, "zzYzz", 'sub arg alias assignment'); }
# Plain copies are not aliases.
{ my $x = "abcdef"; my $c = substr($x, 1, 2); $x = "zzzzzz"; is($c, "bc", 'copy unaffected');
  my @a = (substr($x, 0, 1), substr($x, 1, 1)); $x = "q"; is("@a", "z z", 'list copy unaffected'); }
# Four-argument substr in a loop over a reassigned parent.
{ my $x = "a" x 50; for my $i (0 .. 49) { substr($x, $i, 1, "b"); $x = $x . ""; } is($x, "b" x 50, '4-arg substr loop'); }
# Ternary lvalue.
{ my ($p, $q) = ("abc", "def"); (1 ? substr($p, 0, 1) : substr($q, 0, 1)) = "X"; is($p, "Xbc", 'ternary lvalue substr'); }
# lvalue sub returning substr.
{ my $x = "abcdef"; my $g = sub :lvalue { substr($x, 1, 1) }; $g->() = "__"; is($x, "a__cdef", 'lvalue sub substr'); }
done_testing;
