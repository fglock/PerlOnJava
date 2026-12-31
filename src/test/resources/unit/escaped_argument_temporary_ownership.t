use strict;
use warnings;
use Test::More;

my @destroyed;
{
    package EscapedArgumentGuard;
    sub new { my ($class, $label) = @_; return bless [$label], $class }
    sub DESTROY { push @destroyed, $_[0][0] }
}

sub escape_args { return \@_ }
sub copy_args { my @copy = @_; return \@copy }
sub replace_then_escape {
    $_[0] = EscapedArgumentGuard->new('replacement');
    return \@_;
}
sub shift_then_escape {
    shift;
    return \@_;
}
sub make_pair { return (EscapedArgumentGuard->new('from list'), 'tag') }
sub push_then_escape {
    push @_, EscapedArgumentGuard->new('pushed');
    return \@_;
}

my $escaped = escape_args(EscapedArgumentGuard->new('escaped'), 'marker');
is_deeply(\@destroyed, [], 'escaped argument array keeps its temporary');
is_deeply([ref($escaped->[0]), $escaped->[1]], ['EscapedArgumentGuard', 'marker'], 'escaped array holds the original values');
undef $escaped;
is_deeply(\@destroyed, ['escaped'], 'temporary is destroyed once when the array dies');

@destroyed = ();
my $named = EscapedArgumentGuard->new('named');
my $named_alias = escape_args($named);
undef $named;
is_deeply(\@destroyed, ['named'], 'an escaped caller alias follows undef');
is($named_alias->[0], undef, 'the escaped caller alias no longer has a value');
undef $named_alias;
is_deeply(\@destroyed, ['named'], 'the alias does not add another destruction');

@destroyed = ();
my $copy = copy_args(EscapedArgumentGuard->new('copied'));
is_deeply(\@destroyed, [], 'copy owns its temporary value');
undef $copy;
is_deeply(\@destroyed, ['copied'], 'copy releases the temporary once');

@destroyed = ();
my $replacement = replace_then_escape(EscapedArgumentGuard->new('replaced'));
is_deeply(\@destroyed, ['replaced'], 'only the old argument dies on replacement');
$replacement->[0] = EscapedArgumentGuard->new('second replacement');
is_deeply(\@destroyed, ['replaced', 'replacement'], 'the next assignment retires the escaped replacement');
undef $replacement;
is_deeply(\@destroyed, ['replaced', 'replacement', 'second replacement'],
    'array destruction retires the current temporary');

@destroyed = ();
my $survivor = shift_then_escape(
    EscapedArgumentGuard->new('removed'),
    EscapedArgumentGuard->new('survivor'),
);
is_deeply(\@destroyed, ['removed'], 'a removed argument no longer belongs to the escaped array');
undef $survivor;
is_deeply(\@destroyed, ['removed', 'survivor'], 'the remaining temporary belongs to the array');

@destroyed = ();
my $from_list = escape_args(make_pair());
is_deeply(\@destroyed, [], 'an expanded list result remains alive in escaped arguments');
is($from_list->[1], 'tag', 'the expanded list preserves argument positions');
undef $from_list;
is_deeply(\@destroyed, ['from list'], 'dropping escaped arguments releases expanded list values');

@destroyed = ();
my $stored;
sub store_args { $stored = \@_; return 1 }
store_args(EscapedArgumentGuard->new('stored'));
is_deeply(\@destroyed, [], 'escape through an outer variable holds the temporary');
undef $stored;
is_deeply(\@destroyed, ['stored'], 'clearing outer storage destroys its temporary');

@destroyed = ();
my $pushed = push_then_escape();
is_deeply(\@destroyed, [], 'a pushed temporary also remains in escaped arguments');
undef $pushed;
is_deeply(\@destroyed, ['pushed'], 'dropping escaped arguments releases the pushed temporary');

@destroyed = ();
my $borrow;
{
    my @source = (EscapedArgumentGuard->new('borrowed'));
    $borrow = escape_args(@source);
    is_deeply(\@destroyed, [], 'a borrowed aggregate element has no additional destruction');
}
is_deeply(\@destroyed, [], 'the escaped alias preserves its caller cell after the source goes out of scope');
undef $borrow;
is_deeply(\@destroyed, ['borrowed'], 'the borrowed caller cell releases the value once');

@destroyed = ();
sub observe_args {
    my $ref = \@_;
    is(ref($ref->[0]), 'EscapedArgumentGuard', 'a local reference can still read the active frame');
    undef $ref;
    is_deeply(\@destroyed, [], 'dropping the local reference does not destroy an active argument');
}
observe_args(EscapedArgumentGuard->new('active'));
is_deeply(\@destroyed, ['active'], 'a frame-local reference does not extend an argument past the call');

done_testing();
