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

{
    use feature 'lexical_subs';
    no warnings 'experimental::lexical_subs';

    my sub lex_with_begin {
        my $x;
        BEGIN { $x = 'compile-time'; }
        return $x;
    }
    is(lex_with_begin(), undef, 'inner my $x in my sub is undef on first call despite BEGIN');
    is(lex_with_begin(), undef, 'inner my $x in my sub is undef on second call');
}

{
    use feature 'lexical_subs';
    no warnings 'experimental::lexical_subs';

    my $captured_scalar;
    my @captured_array;
    my %captured_hash;
    sub outer_caller {
        my sub inner_target;
        inner_target();
        sub outer_holder {
            my sub clonable_holder {
                my $x = 'khaki';
                my @a = (10, 20);
                my %h = (k => 'v');
                outer_caller();
                sub inner_target {
                    $captured_scalar = $x;
                    @captured_array  = @a;
                    %captured_hash   = %h;
                }
            }
            clonable_holder();
        }
    }
    outer_holder();
    is($captured_scalar, 'khaki', 'inner sub in my sub sees running clone scalar');
    is_deeply(\@captured_array, [10, 20], 'inner sub in my sub sees running clone array');
    is_deeply(\%captured_hash, { k => 'v' }, 'inner sub in my sub sees running clone hash');
}

{
    use feature 'lexical_subs';
    no warnings 'experimental::lexical_subs';

    my $captured;
    sub anon_outer_caller {
        my sub anon_inner_target;
        anon_inner_target();
        sub anon_outer_holder {
            my $anon = sub {
                my $x = 'from-anon';
                anon_outer_caller();
                sub anon_inner_target {
                    $captured = $x;
                }
            };
            $anon->();
        }
    }
    anon_outer_holder();
    is($captured, 'from-anon', 'inner sub in anonymous sub sees running clone scalar');
}

done_testing();
