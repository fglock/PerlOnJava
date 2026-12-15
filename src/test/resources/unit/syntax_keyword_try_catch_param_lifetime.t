use strict;
use warnings;
use Test::More;
use Syntax::Keyword::Try;

our $destroyed = 0;

{
    package Local::SyntaxKeywordTryCatchCanary;
    sub DESTROY { $main::destroyed++ }
}

try {
    die bless {}, 'Local::SyntaxKeywordTryCatchCanary';
}
catch ($exception) {
}

ok($destroyed, 'catch parameter releases the exception after catch scope');

done_testing();
