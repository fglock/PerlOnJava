use strict;
use warnings;
use Test::More;

BEGIN {
    if ($^X =~ /jperl-exec|jperl/i) {
        require './src/main/perl/lib/Syntax/Keyword/Try.pm';
        $INC{'Syntax/Keyword/Try.pm'} = 'src/main/perl/lib/Syntax/Keyword/Try.pm';
    } else {
        eval { require Syntax::Keyword::Try; 1 }
            or plan skip_all => 'Syntax::Keyword::Try is not installed';
    }
    Syntax::Keyword::Try->import('try');
}

my $caught = eval {
    try {
        die "dynamic import failure\n";
    }
    catch ($error) {
        $error;
    }
};

is($caught, "dynamic import failure\n",
    'BEGIN import activates catch parameter syntax while compiling');

my $disabled = eval q{
    BEGIN { Syntax::Keyword::Try->unimport; }
    try { 1 } catch ($error) { 2 }
};
ok(!defined $disabled, 'BEGIN unimport removes the lexical try syntax');

done_testing();
