use strict;
use warnings;
use Test::More;

my @keys = qw(a b);
my %pairs = map { my $i = $_; { $keys[$i] => [$i + 1] } } 0, 1;
is_deeply(\%pairs, { a => [1], b => [2] }, 'a computed key in a later map statement forms a block');

my $key = 'a';
my @leading = map { { $key => [2] } } 1;
is_deeply(\@leading, [{ a => [2] }], 'the leading inner map brace starts in term context');

my @after_empty = map { ; { $key => [2] } } 1;
is_deeply(\@after_empty, [a => [2]], 'an empty statement ends the initial term context');

my @computed = map { my $i = $_; { ('a' . $i) => [$i + 1] } } 0;
is_deeply(\@computed, [a0 => [1]], 'a parenthesized key expression does not start a constructor statement');

my @concat = do { { 'a' . $key, 2 } };
is_deeply(\@concat, ['aa', 2], 'a literal prefix of a compound key does not start a constructor statement');

sub pair { return ('a', 1) }
my @callback = map { my $i = $_; { pair() } } 1;
is_deeply(\@callback, [a => 1], 'a later brace with a call is a block');
my @initial_callback = map { { pair() } } 1;
is_deeply(\@initial_callback, [{ a => 1 }], 'a leading brace with a call is a constructor');

my @bareword = map { my $i = $_; { name => [$i + 1] } } 0;
is_deeply(\@bareword, [{ name => [1] }], 'a bareword followed immediately by fat comma starts a constructor');
my @quoted = map { my $i = $_; { q(a#b) => [$i + 1] } } 0;
is_deeply(\@quoted, [{ 'a#b' => [1] }], 'a complete quote-like key starts a constructor');
my @number = map { my $i = $_; { 42 => [$i + 1] } } 0;
is_deeply(\@number, [{ 42 => [1] }], 'a numeric key followed immediately by fat comma starts a constructor');

my @forced = map { my $i = $_; +{ $key => [$i + 1] } } 0;
is_deeply(\@forced, [{ a => [1] }], 'unary plus puts the brace in term context');
my $assigned = { $key => [3] };
is_deeply($assigned, { a => [3] }, 'assignment braces remain an anonymous hash');

my @outer = map { my @inner = map { { $key => $_ } } 1; { $key => $inner[0]->{a} } } 1;
is_deeply(\@outer, [a => 1], 'a nested map restores the outer statement context');

my @conditional = map { if ($_ > 0) { { pair() } } } 1;
is_deeply(\@conditional, [a => 1], 'a terminal conditional passes map list context to a bare block');

sub predicate { return defined(wantarray) && !wantarray }
my @filtered = grep { ; { predicate() } } 1, 2;
is_deeply(\@filtered, [1, 2], 'a terminal bare grep block passes scalar context');

done_testing;
