use strict;
use warnings;
use B::Deparse ();
use Test::More;

my $formatter = B::Deparse->new('-si2');

my $list = sub {
    my @first = ("A" .. "C", 'tail');
    my @second = ("May" .. 'Maz');
    return join ":", @first, @second;
};
my $list_source = $formatter->coderef2text($list);
like($list_source, qr/my\(\@first\) = \(\('A', 'B', 'C'\), 'tail'\);/,
    'a list assignment expands a nested constant string range');
like($list_source, qr/my\(\@second\) = \('May', 'Maz'\);/,
    'an enclosed constant range uses its existing list parentheses');
like($list_source, qr/return join\(':', \@first, \@second\);/,
    'join uses parentheses around the parsed argument list');
my $restored = eval 'sub ' . $list_source;
is($restored && $restored->(), $list->(), 'the canonical list form recompiles to the same result');

my $scalar = sub { my $state = "A" .. "C"; $state };
my $dynamic = sub { return ("A" .. "C"); };
like($formatter->coderef2text($scalar), qr/\$state = 'A' \.\. 'C';/,
    'scalar context retains the flip-flop operator');
like($formatter->coderef2text($dynamic), qr/return \(?'A' \.\. 'C'\)?;/,
    'an unknown caller context retains the range expression');

my $left;
my $right;
my $updates = sub { $left= shift; $right= shift if @_; };
my $update_source = $formatter->coderef2text($updates);
like($update_source, qr/\$left = shift\(\);\n {2}\$right = shift\(\) if \@_;\n\}/,
    'statement boundaries and implicit array arguments have canonical spelling');
my $restored_updates = eval 'sub ' . $update_source;
ok($restored_updates, 'the multiline update recompiles') or diag $@;
$restored_updates->('left', 'right') if $restored_updates;
is_deeply([$left, $right], ['left', 'right'], 'both rewritten statements still update their lexicals');

my $explicit = sub { my @values = @_; return shift(@values) };
my $explicit_source = $formatter->coderef2text($explicit);
my $restored_explicit = eval 'sub ' . $explicit_source;
is($restored_explicit && $restored_explicit->(14, 15), 14, 'an explicit array argument stays explicit');

done_testing;
