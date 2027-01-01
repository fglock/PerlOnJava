use strict;
use warnings;
use Test::More;

my @last_out;
for (1..3) {
    last() if $_ == 2;
    push @last_out, $_;
}
is_deeply(\@last_out, [1], 'last() with empty parens exits loop');

my @last_ws;
for (1..3) {
    last ( ) if $_ == 2;
    push @last_ws, $_;
}
is_deeply(\@last_ws, [1], 'last ( ) with whitespace inside parens exits loop');

my @last_nested;
for (1..3) {
    last(()) if $_ == 2;
    push @last_nested, $_;
}
is_deeply(\@last_nested, [1], 'last(()) with nested empty parens exits loop');

my @next_out;
for (1..3) {
    next() if $_ == 2;
    push @next_out, $_;
}
is_deeply(\@next_out, [1, 3], 'next() with empty parens skips iteration');

my @redo_out;
my $i = 0;
for (1..2) {
    $i++;
    redo() if $i == 1;
    push @redo_out, $i;
}
is_deeply(\@redo_out, [2, 3], 'redo() with empty parens restarts iteration');

my @sub_last;
sub helper_last { last() }
for (1..3) {
    push @sub_last, $_;
    no warnings 'exiting';
    helper_last();
}
is_deeply(\@sub_last, [1], 'last() inside subroutine exits enclosing loop');

my @empty_arr;
eval q{
    no warnings 'exiting';
    for (1..3) {
        last(@empty_arr);
    }
};
like($@, qr/Label not found for "last 0"/, 'last(@empty_arr) remains dynamic and evaluates @empty_arr');

done_testing();
