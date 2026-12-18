use strict;
use warnings;
use Test2::V0;

BEGIN {
    plan skip_all => 'Future is not available'
        unless eval { require Future };
    plan skip_all => 'Future::AsyncAwait >= 0.50 is not available'
        unless eval { require Future::AsyncAwait;
                      Future::AsyncAwait->VERSION('0.50') };
    plan skip_all => 'Syntax::Keyword::Try >= 0.22 is not available'
        unless eval { require Syntax::Keyword::Try;
                      Syntax::Keyword::Try->VERSION('0.22') };

    Future::AsyncAwait->import;
    Syntax::Keyword::Try->import;
    diag("Future::AsyncAwait $Future::AsyncAwait::VERSION, " .
         "Syntax::Keyword::Try $Syntax::Keyword::Try::VERSION");
}

{
    async sub with_trycatch {
        my $future = shift;
        my $result;
        try {
            await $future;
            $result = 'result';
        }
        catch ($e) {
            $result = 'oopsie';
        }
        return $result;
    }

    my $future = Future->new;
    my $completed = with_trycatch($future);
    $future->done;
    is(scalar $completed->get, 'result',
        'async try/catch returns after a successful await');

    my $failedFuture = Future->new;
    my $caught = with_trycatch($failedFuture);
    $failedFuture->fail('expected failure');
    is(scalar $caught->get, 'oopsie',
        'dynamic BEGIN import declares the catch variable in an async sub');
}

done_testing();
