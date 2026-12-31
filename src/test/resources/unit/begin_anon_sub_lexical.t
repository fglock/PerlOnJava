use strict;
use warnings;
use Test::More;

{
    my $subr = sub {
        my ($count) = @_;
        my $x;
        BEGIN { $x = 'compile-time'; }
        return $x;
    };
    is($subr->(1), undef, 'inner my $x in anon sub is undef on first call despite BEGIN');
    is($subr->(2), undef, 'inner my $x in anon sub is undef on second call');
}

{
    my $sub_arr = sub {
        my @a;
        BEGIN { @a = (1, 2, 3); }
        return scalar(@a);
    };
    is($sub_arr->(), 0, 'inner my @a in anon sub is empty on first call despite BEGIN');
    is($sub_arr->(), 0, 'inner my @a in anon sub is empty on second call');
}

{
    my $sub_hash = sub {
        my %h;
        BEGIN { %h = (a => 1); }
        return scalar(keys %h);
    };
    is($sub_hash->(), 0, 'inner my %h in anon sub is empty on first call despite BEGIN');
    is($sub_hash->(), 0, 'inner my %h in anon sub is empty on second call');
}

{
    my $outer;
    my $sub_outer = sub {
        BEGIN { $outer = 'from-begin'; }
        return $outer;
    };
    is($sub_outer->(), 'from-begin', 'outer my $outer mutated by BEGIN inside anon sub keeps value on first call');
    is($sub_outer->(), 'from-begin', 'outer my $outer keeps value on second call');
}

done_testing();
