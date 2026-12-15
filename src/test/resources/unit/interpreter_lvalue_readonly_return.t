use strict;
use warnings;
use Test::More tests => 2;

sub scalar_literal_lvalue :lvalue { 'literal' }
sub numeric_literal_lvalue :lvalue { 17 }

for my $case (
    [ \&scalar_literal_lvalue, 'string literal' ],
    [ \&numeric_literal_lvalue, 'numeric literal' ],
) {
    my ($sub, $description) = @$case;
    eval { $sub->() = 'replacement' };
    like($@, qr/^Can't return a readonly value from lvalue subroutine/,
        "$description cannot be returned as an lvalue");
}

done_testing;
