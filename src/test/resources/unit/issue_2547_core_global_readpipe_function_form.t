use strict;
use warnings;
use Test::More tests => 6;

BEGIN {
    *CORE::GLOBAL::readpipe = sub {
        return wantarray ? ('mocked') : 'mocked';
    };
}

{
    package Issue2547Helper;
    sub function_call { scalar readpipe('echo real') }
}

my $scalar = scalar readpipe('echo real');
is($scalar, 'mocked', 'function-form readpipe uses the core override in scalar context');

my @list = readpipe('echo real');
is_deeply(\@list, ['mocked'], 'function-form readpipe uses the core override in list context');

is(Issue2547Helper::function_call(), 'mocked', 'a later package uses the core override');
is(scalar(qx{echo real}), 'mocked', 'qx continues to use the core override');
is(scalar(`echo real`), 'mocked', 'backticks continue to use the core override');

is(scalar(readpipe('echo real')), 'mocked', 'the function override remains active after quote-like calls');
