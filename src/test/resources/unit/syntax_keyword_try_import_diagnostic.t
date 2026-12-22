use strict;
use warnings;
use Test::More;

BEGIN {
    require './src/main/perl/lib/Syntax/Keyword/Try.pm';
    $INC{'Syntax/Keyword/Try.pm'} = 'src/main/perl/lib/Syntax/Keyword/Try.pm';
}

my $loaded = eval q{ use Syntax::Keyword::Try ':unsupported'; 1 };
ok(!$loaded, 'unsupported import option fails');
like($@, qr/Syntax::Keyword::Try: unsupported import option :unsupported/,
    'diagnostic identifies the unsupported option');
like($@, qr/at \(eval \d+\) line 1\./,
    'diagnostic points to the importing source location');

done_testing();
