use strict;
use warnings;
use Test::More tests => 3;
use lib 'src/test/resources/unit/lib';
use Issue2272::RegexPolicy;

my $policy = Issue2272::RegexPolicy->new('/Test::B/');
ok($policy, 'regex-valued configuration constructs the policy');
is(scalar @{ $policy->{regexes} }, 1, 'compiled regex is retained by the policy');
like('Test::Builder', $policy->{regexes}[0], 'compiled regex remains usable');
