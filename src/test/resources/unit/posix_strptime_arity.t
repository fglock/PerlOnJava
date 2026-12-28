use strict;
use warnings;
use Test::More;
plan skip_all => 'requires libc strptime on Linux or macOS'
    unless $^O eq 'linux' || $^O eq 'darwin';

require POSIX::strptime;
POSIX::strptime->import('strptime');

my @iso = POSIX::strptime('2024-02-29T13:14:15Z', '%Y-%m-%dT%H:%M:%SZ');
is_deeply([@iso[0..5]], [15, 14, 13, 29, 1, 124], 'fully qualified ISO 8601 call');
my @offset = strptime('2024-02-29 13:14:15 +0000', '%F %T %z');
is_deeply([@offset[0..5]], [15, 14, 13, 29, 1, 124], 'format parses numeric zone offset');
my @localized = strptime('29 February 2024', '%d %B %Y');
is_deeply([@localized[3..5]], [29, 1, 124], 'format parses C-locale month name');
my @partial = strptime('2024-02-X', '%Y-%m-%d');
is_deeply([@partial[3..5]], [undef, 1, 124], 'mismatch preserves preceding parsed fields');
my @from_export = strptime('13:14:15', '%T');
is(scalar strptime('13:14:15', '%T'), $from_export[-1], 'scalar context returns final field');
for my $args ([], ['2024-02-29'], ['2024-02-29', '%F', 'extra']) {
    my $ok = eval { my @unused = strptime(@$args); 1 };
    ok(!$ok, 'strptime rejects argument count ' . @$args);
    like($@, qr/^Usage: POSIX::strptime::strptime\(input, format\)/,
        'wrong arity reports the native usage diagnostic');
}

done_testing();
