use strict;
use warnings;
use Test::More;

# A list assignment in a subroutine leaves copied cells that are released at
# a later statement boundary of an enclosing frame. These cases check that
# object lifetimes are unchanged when further calls run nested statements
# before that boundary is reached.

my @log;

{
    package Tracked;
    sub new { my ($class, $name) = @_; return bless { name => $name }, $class }
    sub name { return $_[0]{name} }
    sub DESTROY { push @log, "destroy $_[0]{name}" }
}

sub pair { return (Tracked->new($_[0]), 1) }

sub nested {
    my ($label) = @_;
    my $sum = 0;
    for my $i (1 .. 3) {
        $sum += $i;
    }
    push @log, "nested $label";
    return $sum;
}

sub holds_across_nested_call {
    my ($object, $flag) = pair('held');
    nested('held');
    push @log, 'holder end';
    return;
}

@log = ();
holds_across_nested_call();
push @log, 'after holder';
is_deeply(\@log,
    ['nested held', 'holder end', 'destroy held', 'after holder'],
    'list-assigned object lives until its lexical leaves scope');

sub clears_before_nested_call {
    my ($object) = pair('cleared');
    undef $object;
    push @log, 'cleared';
    nested('cleared');
    return;
}

@log = ();
clears_before_nested_call();
push @log, 'after clear';
is_deeply(\@log,
    ['destroy cleared', 'cleared', 'nested cleared', 'after clear'],
    'clearing a list-assigned lexical destroys the object before nested calls');

sub discards_in_condition {
    my $count = 0;
    my $object;
    while (($object = Tracked->new('loop' . $count))->name eq 'loop0') {
        $count++;
    }
    nested('condition');
    push @log, 'condition end';
    return;
}

@log = ();
discards_in_condition();
push @log, 'after condition';
is_deeply(\@log,
    ['destroy loop0', 'nested condition', 'condition end', 'destroy loop1',
     'after condition'],
    'object assigned in a loop condition survives a following nested call');

sub calls_in_same_statement {
    (my ($object, $flag) = pair('same')), nested('same');
    push @log, 'same end';
    return;
}

@log = ();
calls_in_same_statement();
push @log, 'after same';
is_deeply(\@log,
    ['nested same', 'same end', 'destroy same', 'after same'],
    'call in the statement of a list assignment keeps the object alive');

sub temporary_only {
    my ($flag) = (pair('temporary'))[1];
    nested('temporary');
    push @log, 'temporary end';
    return $flag;
}

@log = ();
temporary_only();
push @log, 'after temporary';
is_deeply(\@log,
    ['destroy temporary', 'nested temporary', 'temporary end', 'after temporary'],
    'unassigned temporary is destroyed at its statement, before nested calls');

sub dies_in_nested_call {
    my ($object, $flag) = pair('unwound');
    nested('unwound');
    die "failed\n";
}

@log = ();
my $ok = eval { dies_in_nested_call(); 1 };
push @log, 'after eval';
ok(!$ok, 'nested failure propagates');
is_deeply(\@log,
    ['nested unwound', 'destroy unwound', 'after eval'],
    'list-assigned object is released when an exception unwinds its frame');

sub recurses {
    my ($depth) = @_;
    my ($object, $flag) = pair("level$depth");
    recurses($depth - 1) if $depth > 1;
    nested("level$depth");
    return;
}

@log = ();
recurses(3);
push @log, 'after recursion';
is_deeply(\@log,
    ['nested level1', 'destroy level1', 'nested level2', 'destroy level2',
     'nested level3', 'destroy level3', 'after recursion'],
    'each recursion level releases its own list-assigned object');

sub returns_list_assigned {
    my ($object, $flag) = pair('returned');
    nested('returned');
    return $object;
}

@log = ();
{
    my ($kept) = returns_list_assigned();
    nested('kept');
    push @log, 'kept ' . $kept->name;
}
push @log, 'after returned';
is_deeply(\@log,
    ['nested returned', 'nested kept', 'kept returned', 'destroy returned',
     'after returned'],
    'returned list-assigned object lives until the receiving lexical leaves scope');

done_testing();
