use strict;
use warnings;
use Test::More;
use Encode ();

# Encode::Alias is loaded by Encode itself, so alias spellings resolve
# without the caller loading it first.
for my $name ('windows 1252', 'windows-1252', 'WINDOWS_1252', 'cp1252') {
    my $enc = Encode::find_encoding($name);
    ok($enc, "find_encoding('$name') finds an encoding");
    is($enc ? $enc->name : undef, 'cp1252', "find_encoding('$name') is cp1252");
}
is(Encode::find_encoding('no-such-encoding'), undef, 'an unknown name is not found');

done_testing;
