use strict;
use warnings;
use Test::More;
use feature "lexical_subs", "state";

{
    my sub lex_echo { return "arg:" . $_[0] }
    my sub lex_zero { return "zero" }
    my sub lex_proto ($) { return "proto:" . $_[0] }
    state sub state_echo { return "state:" . $_[0] }

    package Helper {
        sub collect {
            my ($self, @args) = @_;
            return join("|", @args);
        }
        sub m {
            my ($self, @args) = @_;
            return "method:" . join("|", @args);
        }
    }

    my sub m { return "lexical" }

    for (1) {
        is(Helper->collect((lex_echo $_), 0), "arg:1|0",
            "unparenthesized my sub inside ->method((sub $_), 0)");
    }

    is(Helper->collect(lex_echo "ok"), "arg:ok",
        "unparenthesized my sub with string arg inside ->method(...)");

    is(Helper->collect(lex_zero), "zero",
        "zero-argument my sub inside ->method(...) is called, not passed as CODE");

    is(Helper->collect(state_echo "hi"), "state:hi",
        "unparenthesized state sub inside ->method(...)");

    is(Helper->collect(lex_proto "x", "y"), "proto:x|y",
        "prototyped my sub ($) inside ->method(...) respects prototype");

    is(Helper->m("a"), "method:a",
        "Class->m(...) dispatches to method even when my sub m is in scope");

    is(Helper->m(), "method:",
        "Class->m() dispatches to method even when my sub m is in scope");

    my $meth = "collect";
    is(Helper->$meth(lex_echo "dyn"), "arg:dyn",
        "unparenthesized my sub inside ->\$meth(...)");

    my @mapped = map { Helper->collect(lex_echo $_) } ("a", "b");
    is_deeply(\@mapped, ["arg:a", "arg:b"],
        "my sub inside ->method(...) inside map block");

    my sub cmp_rev { $b cmp $a }
    my @sorted = sort cmp_rev qw(a c b);
    is_deeply(\@sorted, [qw(c b a)],
        "sort with lexical sub comparator still works");
}

done_testing();
