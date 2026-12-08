use strict;
use warnings;
use Test::More tests => 4;

{
    my $lexical = 'defining scope';
    eval q{
        sub issue_2359_eval_defined_sub {
            eval '$lexical';
        }
    };
    is($@, '', 'sub containing string eval compiles');

    {
        my $lexical = 'dynamic caller';
        is(issue_2359_eval_defined_sub(), 'defining scope',
            'string eval uses the subroutine definition lexical');
    }
}

{
    my $goto_lexical = 2;
    sub issue_2359_eval_goto_target { eval '$goto_lexical' }
    eval q{
        sub issue_2359_eval_goto_wrapper {
            my $wrapper_lexical = 99;
            goto &issue_2359_eval_goto_target;
        }
    };

    {
        my $goto_lexical = 88;
        is(issue_2359_eval_goto_wrapper(), 2,
            'goto preserves the eval target definition lexical');
    }
}

{
    my $factorial_sentinel = 1;
    eval q{
        sub issue_2359_eval_recurse {
            my $n = shift;
            return 1 if $n < 1;
            return 0 if eval '$factorial_sentinel' != 1;
            return $n * issue_2359_eval_recurse($n - 1);
        }
    };

    {
        my $factorial_sentinel = 88;
        is(issue_2359_eval_recurse(5), 120,
            'recursive string eval keeps the defining lexical when shadowed');
    }
}
