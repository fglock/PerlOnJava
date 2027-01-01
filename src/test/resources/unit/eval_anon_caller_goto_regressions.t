use strict;
use warnings;
use Test::More tests => 7;

# 1. Lazy JVM compilation of anonymous sub after aborted JVM compilation
#    of an enclosing interpreter-fallback unit must not reuse stale
#    emittedJvmLexicalSlot annotations.
{
    my $v1 = 1;
    my $v2 = 2;
    {
        my $b = 'wrong';
        my $x = sub {
            my $b = 'right';
            is(eval('"$b"'), 'right', 'eval sees inner lexical after fallback');
        };
        $x->();
    }
    my $v3 = 3;
    my $v4 = 4;
    is($v1 + $v2 + $v3 + $v4, 10, 'outer lexicals intact');
    if ($ENV{_PERLONJAVA_NONEXISTENT_EVAL_FLAG}) {
        eval;
    }
}

# 2. Anonymous sub with local goto labels in interpreter-fallback / string eval
#    retains Perl 5.44 construct-entry diagnostic.
{
    for my $op ('||', '&&') {
        my @warnings;
        local $SIG{__WARN__} = sub { push @warnings, @_ };
        eval <<"END_CODE";
            local \$_;
            sub { goto lbl; \$_ $op do { lbl: "w" } }->();
END_CODE
        my $matched = ($@ && $@ =~ /Use of "goto" to jump into a construct/)
            || (grep { /Use of "goto" to jump into a construct/ } @warnings);
        ok($matched, "goto into $op construct reports construct-entry diagnostic");
    }
}

# 3. &CORE::caller(1) in list context skips CORE::caller wrapper frame.
{
    my ($amp_sub, $dir_sub, $amp_hasargs, $dir_hasargs);
    my $check = sub {
        my @amp = &CORE::caller(1);
        my @dir = caller(1);
        ($amp_sub, $dir_sub) = ($amp[3], $dir[3]);
        ($amp_hasargs, $dir_hasargs) = ($amp[4], $dir[4]);
    };
    my $wrapper = sub {
        package CallerTestPkg;
        $check->();
    };
    &$wrapper;
    is($amp_sub, $dir_sub, '&CORE::caller(1)[3] matches caller(1)[3]');
    like($amp_sub, qr/::__ANON__\z/, '&CORE::caller(1)[3] reports __ANON__');
    is(!!$amp_hasargs, !!$dir_hasargs, '&CORE::caller(1)[4] hasargs matches caller(1)[4]');
}
