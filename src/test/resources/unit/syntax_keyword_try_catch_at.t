use strict;
use warnings;
use Test::More;

if ($^X !~ /jperl-exec|jperl/i) {
    plan skip_all => 'Syntax::Keyword::Try catch syntax requires the parser plugin';
}

BEGIN {
    require './src/main/perl/lib/Syntax/Keyword/Try.pm';
    $INC{'Syntax/Keyword/Try.pm'} = 'src/main/perl/lib/Syntax/Keyword/Try.pm';
}

my $caught = eval q{
    use Syntax::Keyword::Try;
    my $message;
    try { die "caught\n" }
    catch { $message = $@ }
    $message;
};
die $@ if $@;
is($caught, "caught\n", 'unbound catch leaves the exception in $@');

done_testing();
