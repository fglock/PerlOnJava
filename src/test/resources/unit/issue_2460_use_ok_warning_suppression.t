use strict;
use warnings;
BEGIN { $^W = 1 }
use Test::More;
use lib 'src/test/resources/unit/fixtures';

my @warnings;
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    use_ok('Issue2460::Worker');
}
is_deeply(\@warnings, [], 'use_ok preserves the module warning policy');
done_testing();
