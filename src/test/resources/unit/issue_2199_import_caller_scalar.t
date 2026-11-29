use strict;
use warnings;
use Test::More;
use lib 'src/test/resources/unit/lib';

{
    package Issue2199::Target;
    use Issue2199::Child;
}

is(
    $Issue2199::CallerImporter::INTO,
    'Issue2199::Target',
    'scalar caller assigned to a hash entry in inherited import returns the importing package',
);

done_testing;
