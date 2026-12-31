use strict;
use warnings;
use List::MoreUtils::XS qw(part);
use Test::More;

is(prototype(\&part), '&@', 'part retains its callback prototype');
ok(List::MoreUtils::XS::_XScompiled(), 'the compatibility backend is active');

sub object_partition {
    my $block = $_[0];
    return part(\&{$block}, @{$_[1]});
}

sub vmethod_partition {
    my $block = $_[1];
    return part(\&{$block}, @{$_[0]});
}

my $source = [1, 2, 3, 4];
my @object = object_partition(sub { $_[1][$_ - 1] % 2 }, $source);
is_deeply(\@object, [[2, 4], [1, 3]], 'object wrapper exposes its array argument');
my @vmethod = vmethod_partition($source, sub { $_[0][$_ - 1] % 2 });
is_deeply(\@vmethod, [[2, 4], [1, 3]], 'vmethod wrapper exposes its array argument');

sub mutation_test {
    my @items = (3, 5);
    my @contexts;
    my @groups = part {
        push @contexts, defined(wantarray) && !wantarray;
        $_[0] += 10;
        $_++;
        $_ == 4 ? 1 : 3;
    } @items;
    return (\@items, \@groups, \@contexts);
}

my $marker = 1;
my ($items, $groups, $contexts) = mutation_test($marker);
is($marker, 21, 'callback arguments retain their original aliases');
is_deeply($items, [4, 6], 'the default scalar aliases the partition input');
is_deeply($groups, [undef, [4], undef, [6]], 'partition output is sparse and keeps input order');
is_deeply($contexts, [1, 1], 'each callback runs in scalar context');
$items->[1] = 50;
is_deeply($groups->[3], [6], 'the partitions contain copies of the input scalars');

my @redirected = part { $_ == 1 ? 2 : -1 } 1, 2;
is_deeply(\@redirected, [undef, undef, [1, 2]], 'negative indices are relative to the last partition');
eval { my @bad = part { $_ == 1 ? 2 : -7 } 1, 2 };
like($@, qr/^Modification of non-creatable array value attempted, subscript -4/,
    'an invalid negative index reports the adjusted subscript');

my $last = part { $_ % 2 } 1 .. 4;
is_deeply($last, [1, 3], 'scalar context returns the final partition');
my $empty = part { die 'unexpected callback' } ();
is($empty, undef, 'scalar context on empty input returns undef');

{
    local $_ = 'outer topic';
    my $input = 1;
    eval { my @ignored = part { $_++; die "callback failure\n" } $input };
    is($@, "callback failure\n", 'callback exceptions propagate');
    is($input, 2, 'updates before a callback exception are preserved');
    is($_, 'outer topic', 'callback exceptions restore the original topic');
    eval { my @ignored = part { $_ = 2; 0 } 1 };
    like($@, qr/^Modification of a read-only value/, 'literal input is readonly through the topic');
    is($_, 'outer topic', 'the topic is restored after a readonly error');
}

{
    package PartCallable;
    use overload '&{}' => sub { $_[0]{callback} };
    sub new { bless { callback => $_[1] }, $_[0] }
}
my $callable = PartCallable->new(sub { $_ % 2 });
my @wrapped = &part($callable, 1, 2);
is_deeply(\@wrapped, [[2], [1]], 'callable objects can partition inputs');
eval { &part('not a callback') };
like($@, qr/^Usage: List::MoreUtils::XS::part\(code, \.\.\.\)/,
    'an invalid callback is rejected even for empty input');

my @warning;
{
    local $SIG{__WARN__} = sub { push @warning, @_ };
    my @default = part { undef } 7, 8;
    is_deeply(\@default, [[7, 8]], 'undefined indices select partition zero');
}
is(scalar @warning, 2, 'undefined indices warn on each callback');

@warning = ();
{
    no warnings 'uninitialized';
    local $SIG{__WARN__} = sub { push @warning, @_ };
    my @default = part { undef } 7;
    is_deeply(\@default, [[7]], 'lexically suppressed warnings leave the result intact');
}
is_deeply(\@warning, [], 'the caller can suppress the undefined-index warning');
{
    use warnings FATAL => 'uninitialized';
    eval { my @default = part { undef } 7 };
    like($@, qr/^Use of uninitialized value/, 'the caller can make the warning fatal');
}

done_testing;
