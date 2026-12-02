use strict;
use warnings;
use Test::More;
use Scalar::Util qw(weaken);

# Argument arrays may be reused between calls. Reuse must not keep values
# alive after their callers drop them, and must not clear values a callee
# kept through @_ or an element alias.

my @kept_arrays;
my @kept_aliases;

sub plain       { return scalar @_ }
sub shifting    { my $x = shift; return ref $x }
sub keep_array  { push @kept_arrays, \@_; return scalar @_ }
sub keep_alias  { push @kept_aliases, \$_[0]; return 1 }
sub nested      { return plain(@_, 'extra') + plain(@_) }

sub dropped_after {
    my ($call) = @_;
    my @weak;
    for my $n (1 .. 3000) {
        my $obj = { n => $n, payload => [ 1 .. 5 ] };
        my $weak = $obj;
        weaken($weak);
        $call->($obj, "text$n", $n);
        undef $obj;
        push @weak, $weak;
    }
    return scalar grep { defined } @weak;
}

is dropped_after(sub { plain(@_) }), 0, 'plain call releases argument values';
is dropped_after(sub { shifting(@_) }), 0, 'shift in callee releases argument values';
is dropped_after(sub { nested(@_) }), 0, 'nested calls release argument values';
is dropped_after(sub { &plain }), 0, '&sub call sharing @_ releases argument values';
is dropped_after(sub { my $r = eval { plain(@_) }; $r }), 0, 'call inside eval releases argument values';

# A callee that keeps \@_ keeps temporaries passed to it alive, and only those.
my ($alive_weak, $freed_weak);
{
    my $lose = { name => 'lost' };
    $freed_weak = $lose;
    weaken($freed_weak);
    my $temporary = { name => 'kept' };
    $alive_weak = $temporary;
    weaken($alive_weak);
    keep_array({ name => 'kept', also => $temporary });
    plain($lose);
}
ok !defined $freed_weak, 'value only passed to another call is released';
is $kept_arrays[0][0]{name}, 'kept', 'kept @_ still holds its temporary argument';

for my $round (1 .. 2000) {
    plain($round, [ $round ]);
    plain($round);
}
is $kept_arrays[0][0]{name}, 'kept', 'kept @_ is not overwritten by later calls';

# A kept element alias stays bound to the caller's variable.
my $target = 'before';
keep_alias($target);
${ $kept_aliases[0] } = 'after';
is $target, 'after', 'kept \$_[0] aliases the caller variable';
for (1 .. 2000) { plain($target, 1) }
is ${ $kept_aliases[0] }, 'after', 'kept alias unchanged by later calls';

done_testing;
