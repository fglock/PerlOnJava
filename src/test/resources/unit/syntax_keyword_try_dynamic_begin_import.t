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
    Syntax::Keyword::Try->import;
}

my $caught;
try {
    die "dynamic import failure\n";
}
catch ($error) {
    $caught = $error;
}
is($caught, "dynamic import failure\n",
    'BEGIN import activates catch parameter syntax while compiling');

my $caught_without_variable;
try {
    die "dynamic import without parameter\n";
}
catch {
    $caught_without_variable = $@;
}
is($caught_without_variable, "dynamic import without parameter\n",
    'BEGIN import enables the default catch without a variable');

my $no_finally = eval q{
    BEGIN { Syntax::Keyword::Try->import('-no_finally'); }
    try { 123 } finally { 456 }
};
ok(!defined $no_finally, 'dynamic -no_finally rejects a finally clause');
like($@, qr/^finally \{\} is not permitted here /,
    'dynamic -no_finally reports the source diagnostic');

my $disabled = eval q{
    BEGIN { Syntax::Keyword::Try->unimport; }
    try { 1 } catch ($error) { 2 }
};
ok(!defined $disabled, 'BEGIN unimport removes the lexical try syntax');

done_testing();
