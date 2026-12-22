use strict;
use warnings;
use re 'eval';
use Test::More;

for my $pattern (
    '(?{ { 1; return "xyz"} })',
    '((??{ { 1; return "xyz" } }))',
    '((?(?{ { 1; return 1 } })abc|xyz))',
    '((?(?{ { 1; return 0 } })abc|xyz))',
) {
    my @warnings;
    {
        local $SIG{__WARN__} = sub { push @warnings, @_ };
        my $regexp = eval "qr/$pattern/";
        die $@ if $@;
        ok($regexp, "regex callback compiles: $pattern");
    }
    is_deeply(\@warnings, [], "regex callback body does not warn about its internal constant: $pattern");
}

my @ordinary_warnings;
{
    local $SIG{__WARN__} = sub { push @ordinary_warnings, @_ };
    eval q{ use warnings; 42; 1; };
    die $@ if $@;
}
like($ordinary_warnings[0] // '', qr/Useless use of a constant \(42\) in void context/,
    'ordinary void-context constant warning remains enabled');

done_testing();
