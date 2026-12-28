use strict;
use warnings;
use B::Deparse ();
use Test::More;

my $formatter = B::Deparse->new('-si2');
my $first = eval q{
#line 25 "named-eval-source.pl"
    sub EvalDeparse::first { 23 }
    \&EvalDeparse::first;
};
ok($first, 'string eval returns its lazy named subroutine') or diag $@;
my $first_source = $formatter->coderef2text($first);
like($first_source, qr/\b23;/, 'an uncalled named subroutine can be deparsed after eval');
my $first_copy = eval 'sub ' . $first_source;
is($first_copy && $first_copy->(), 23, 'the first exact eval body compiles and executes');

my $other = eval q{
#line 25 "named-eval-source.pl"
    sub EvalDeparse::other { 41 }
    \&EvalDeparse::other;
};
ok($other, 'a later eval can declare a different named subroutine at the same reported location')
    or diag $@;
is($other && $other->(), 41, 'calling the second subroutine materializes its body');
my $other_source = $formatter->coderef2text($other);
my $other_copy = eval 'sub ' . $other_source;
is($other_copy && $other_copy->(), 41, 'the materialized subroutine retains its own source');
my $first_again = eval 'sub ' . $formatter->coderef2text($first);
is($first_again && $first_again->(), 23, 'compiling another eval does not replace the first source');

done_testing;
