use strict;
use warnings;
use Test::More;
use File::Temp qw(tempfile);

my ($input, $path) = tempfile();
print {$input} "one\ntwo\nthree\n" or die "write input: $!";
close $input or die "close input: $!";

my $error = '';
local $SIG{__WARN__} = sub { $error .= join '', @_ };
{
    local @ARGV = ($path, 'echo foo |');
    eval {
        while (<<>>) { }
        1;
    };
    $error .= $@;
}

like($error, qr/Can't open echo foo \|: .* at .* line \d+, <> line 3\./,
    'failed ARGV open retains the closed input line context');

done_testing();
