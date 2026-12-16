use strict;
use warnings;
use Test::More tests => 2;

sub caller_hints { (caller(0))[10] // {} }

my @iterations = (1, 2);
for my $iteration (@iterations) {
    if ($iteration) {
        BEGIN { $^H{'PerlOnJava::inner_scope_probe'} = 1 }
    }

    my $hints = caller_hints();
    ok(!exists $hints->{'PerlOnJava::inner_scope_probe'},
        "nested hint scope is restored after foreach statement $iteration");
}
