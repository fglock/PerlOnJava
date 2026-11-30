use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken isweak);

# Repeated calls that pass the same long-lived cell must not leave per-call
# argument arrays registered on that cell, and must keep argument semantics.

sub noshift { return $_[0] + 1 }
sub shifter { my $x = shift; my $y = shift; return $x + $y }
sub modify  { $_[0]++ }

my ($sum, $m) = (0, 2);
for (my $i = 0; $i < 60000; $i++) {
    $sum += noshift($i);
    $sum += shifter($i, $m);
}
is($sum, 60000 * 59999 / 2 * 2 + 60000 + 60000 * 2, 'long call loop over reused cells');

# Aliasing through @_ is preserved.
my $v = 5;
modify($v) for 1 .. 3;
is($v, 8, '@_ aliases the caller variable across calls');

# An object passed as an argument is destroyed exactly when its last owner goes.
my $destroyed = 0;
{
    package Counted;
    sub new { bless {}, shift }
    sub DESTROY { $destroyed++ }
}
sub use_obj { my $o = shift; return ref $o }
{
    my $obj = Counted->new;
    use_obj($obj) for 1 .. 100;
    is($destroyed, 0, 'argument calls do not destroy a live object');
}
is($destroyed, 1, 'object destroyed once after scope exit');

# \@_ retained past the call keeps the cell reachable and aliased.
sub keep_args { return \@_ }
my $cell = 10;
my $kept = keep_args($cell);
$kept->[0] = 11;
is($cell, 11, 'retained \@_ still aliases the cell');

# Weak references to an argument object survive calls and clear on release.
my $weak;
{
    my $strong = Counted->new;
    $weak = $strong;
    weaken($weak);
    use_obj($strong) for 1 .. 10;
    ok(isweak($weak) && defined $weak, 'weak ref intact after argument calls');
}
ok(!defined $weak, 'weak ref cleared after last owner leaves');

done_testing;
