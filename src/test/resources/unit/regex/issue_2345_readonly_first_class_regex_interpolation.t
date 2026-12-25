use strict;
use warnings;
use Test::More;

my $ordinary = 'a+';
my $ordinary_regex = qr/$ordinary/;
my $ordinary_outer = qr/\A(?:$ordinary_regex)\z/;
ok('aaa' =~ $ordinary_outer, 'ordinary first-class regex interpolation works');

my $recursive;
{
    use re qw{ eval };
    my $pattern = '(??{ "a" })';
    $recursive = qr/$pattern/;
}
Internals::SvREADONLY($recursive, 1);
my $outer = eval { qr/\A(?:$recursive)\z/ };
ok(defined($outer), 'read-only first-class regex retains executable provenance');
ok(defined($outer) && 'a' =~ $outer,
    'interpolated read-only first-class regex matches');

my $plain_source = '(??{ "a" })';
my $plain_accepted = eval {
    my $untrusted = qr/\A(?:$plain_source)\z/;
    'a' =~ $untrusted;
};
ok(!$plain_accepted, 'plain executable source remains rejected without re eval');
like($@, qr/Eval-group not allowed at runtime/, 'plain source rejection is reported');

done_testing();
