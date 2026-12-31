use strict;
use warnings;
use Test::More;

sub is_empty_jar {
    my ($self) = @_;
    return if !keys %{$self->{jar}} || die 'empty jar did not short circuit';
    die 'empty jar did not return';
}

my $empty = {};
my $finished = eval { is_empty_jar($empty); 1 };
ok($finished, 'negated keys accepts an uninitialized hash element') or diag $@;
is_deeply($empty->{jar}, {}, 'negated keys vivifies the missing hash element');

my $lexical;
my $word_negation = eval { not(keys %$lexical) };
ok($word_negation, 'word negation also accepts an undefined hash reference') or diag $@;
is_deeply($lexical, {}, 'word negation vivifies the lexical hash reference');

my $nonempty = { jar => { session => 1 } };
ok(!(!keys %{$nonempty->{jar}}), 'negated keys still detects a nonempty hash');

my $ordinary = {};
is(scalar(keys %{$ordinary->{jar}}), 0, 'ordinary scalar keys returns zero');
is_deeply($ordinary->{jar}, {}, 'ordinary scalar keys vivifies the hash element');

my $rvalue = {};
my $copied = eval { my %copy = %{$rvalue->{jar}}; 1 };
ok(!$copied, 'strict rvalue hash dereference still rejects undef');
like($@, qr/Can't use an undefined value as a HASH reference/, 'strict rvalue diagnostic');

my $symbolic = 'NegatedHashKeysFixture::slot';
my $symbolic_result = eval { my $count = !keys %$symbolic; 1 };
ok(!$symbolic_result, 'negated keys still rejects symbolic references under strict refs');
like($@, qr/while "strict refs" in use/, 'symbolic hash reference diagnostic');

done_testing();
