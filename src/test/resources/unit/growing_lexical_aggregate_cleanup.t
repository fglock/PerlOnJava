use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

# Scope-exit cleanup while a lexical aggregate keeps growing must not revisit
# the whole growing graph on every exit.
my $destroyed = 0;
{ package Leaf; sub new { bless { v => $_[1] }, $_[0] } sub DESTROY { $destroyed++ } }

sub emit {
    my ($out, $depth, $prefix) = @_;
    if ($depth == 0) {
        my $leaf = Leaf->new($prefix);
        push @$out, { path => $prefix, leaf => $leaf };
        return;
    }
    for my $d (0 .. 3) {
        my $child = "$prefix$d";
        emit($out, $depth - 1, $child);
    }
}

my @output;
emit(\@output, 8, '');
is(scalar(@output), 65536, 'all 4^8 leaves collected in the growing lexical array');
is($destroyed, 0, 'no leaf destroyed while the output array owns it');
is($output[-1]{path}, '33333333', 'last leaf path intact');

my $probe = $output[100]{leaf};
weaken(my $weak = $probe);
undef $probe;
ok(defined $weak, 'weak ref to a leaf stays valid while the array owns it');

@output = ();
is($destroyed, 65536, 'clearing the aggregate destroys every leaf exactly once');
ok(!defined $weak, 'weak ref cleared after the aggregate released the leaf');

done_testing;
