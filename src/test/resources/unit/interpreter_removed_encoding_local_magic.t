use strict;
use warnings;
use Test::More tests => 2;

my $local_error = eval q{ local ${^ENCODING}; 1 };
ok($local_error, 'localizing ${^ENCODING} remains permitted');

my $assignment_error = eval q{
    { local ${^ENCODING}; }
    ${^ENCODING} = 42;
    1;
};
ok(!$assignment_error && $@ =~ /\$\{\^ENCODING\} is no longer supported/,
    'local scope exit retains the special assignment behavior');

done_testing;
