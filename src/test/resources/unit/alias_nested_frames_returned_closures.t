use strict;
use warnings;
use Test::More;

# Aliasing a lexical that belongs to an active caller frame must not disturb
# that caller's lexical, and closures returned inside aggregates must keep
# their captured cells alive.

sub alias_in_callee {
    my ($ref) = @_;
    for my $x ($$ref) {      # alias a caller lexical in this frame
        $x .= '!';
    }
    return $$ref;
}

sub middle {
    my $v = 'a';
    my $r = alias_in_callee(\$v);
    return "$r|$v";
}

sub outer {
    my $v = 'z';
    my @seen = (middle(), alias_in_callee(\$v), $v);
    return join ',', @seen;
}
is(outer(), 'a!|a!,z!,z!', 'aliases across nested active frames mutate only the aliased cell');

sub nested_depth {
    my ($n, $cell) = @_;
    return $$cell if $n == 0;
    for my $alias ($$cell) { $alias++ }
    return nested_depth($n - 1, $cell);
}
my $count = 0;
is(nested_depth(50, \$count), 50, 'aliasing through deep recursion keeps one shared cell');
is($count, 50, 'caller lexical updated by aliases in every frame');

sub make_counters {
    my $n = shift;
    my @subs;
    for my $i (1 .. $n) {
        my $c = $i * 10;
        push @subs, sub { return $c++ };
    }
    return { list => \@subs, nested => [ { code => $subs[0] } ] };
}
my $set = make_counters(3);
is($set->{list}[0]->(), 10, 'closure inside aggregate keeps its captured cell');
is($set->{list}[0]->(), 11, 'captured cell persists between calls');
is($set->{list}[2]->(), 30, 'sibling closure has an independent cell');
is($set->{nested}[0]{code}->(), 12, 'doubly nested closure shares the same cell');

my @all;
push @all, @{ make_counters(2)->{list} } for 1 .. 2000;
is(scalar(@all), 4000, 'many returned closure aggregates are retained');
is($all[-1]->(), 20, 'last closure still works after many returns');

done_testing;
