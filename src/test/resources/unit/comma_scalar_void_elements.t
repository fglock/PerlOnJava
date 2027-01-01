use strict;
use warnings;
use Test::More;

sub ctx {
    return defined wantarray ? (wantarray ? 'list' : 'scalar') : 'void';
}

{
    my @seen;
    sub record_ctx {
        my $c = defined wantarray ? (wantarray ? 'list' : 'scalar') : 'void';
        push @seen, $c;
        return scalar(@seen);
    }

    my $v = scalar(record_ctx(), record_ctx(), record_ctx());
    is($v, 3, 'scalar comma returns last element');
    is_deeply(\@seen, ['void', 'void', 'scalar'],
        'comma in scalar(...) evaluates non-last elements in void context');
}

{
    my @seen;
    sub cond_ctx {
        push @seen, defined wantarray ? (wantarray ? 'list' : 'scalar') : 'void';
        return @seen == 2 ? 1 : 0;
    }

    my $res = (cond_ctx(), cond_ctx()) ? 't' : 'f';
    is($res, 't', 'ternary condition comma returns last element truthiness');
    is_deeply(\@seen, ['void', 'scalar'],
        'comma in ternary condition evaluates non-last element in void context');
}

{
    my @seen;
    sub last_ctx {
        push @seen, defined wantarray ? (wantarray ? 'list' : 'scalar') : 'void';
        return scalar(@seen);
    }

    my $val = (last_ctx(), last_ctx(), last_ctx());
    is($val, 3, 'parenthesized comma in scalar assignment returns last element');
    is_deeply(\@seen, ['void', 'void', 'scalar'],
        'comma in scalar assignment evaluates non-last elements in void context');
}

done_testing();
