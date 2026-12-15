use strict;
use warnings;
use Test::More tests => 2;

sub caller_line_after_helper {
    my ($depth) = @_;
    my @caller = caller($depth);
    return $caller[2];
}

my $eval_line = __LINE__ + 2;
my $eval_caller_line;
eval {
    $eval_caller_line = caller_line_after_helper(1);
};
is($eval_caller_line, $eval_line,
    'inline eval caller frame reports the eval entry line');

my $direct_line = __LINE__ + 1;
my $direct_caller_line = caller_line_after_helper(0);
is($direct_caller_line, $direct_line,
    'ordinary caller frame reports its call statement line');

done_testing;
