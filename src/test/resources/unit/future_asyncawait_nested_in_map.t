use strict;
use warnings;
use Test::More;

BEGIN {
    # The test creates callbacks without invoking their async bodies.
    unless (eval { require Future; 1 }) {
        package Future;
        our $VERSION = '0.52';
        $INC{'Future.pm'} = __FILE__;
    }
    plan skip_all => 'Future::AsyncAwait is unavailable'
        unless eval { require Future::AsyncAwait; 1 };
    Future::AsyncAwait->import;
}

my $fallback = 'pass through';
my @middleware = map {
    my $middleware = $_;
    ref($middleware) eq 'CODE'
        ? sub {
            my ($app) = @_;
            return async sub {
                await $middleware->(async sub { await $app->() });
            };
        }
        : $middleware
} (sub {}, $fallback);

is(ref($middleware[0]), 'CODE', 'map produces the middleware wrapper');
is(ref($middleware[0]->(sub {})), 'CODE', 'wrapper produces the nested async callback');
is($middleware[1], $fallback, 'non-code middleware passes through');
done_testing;
