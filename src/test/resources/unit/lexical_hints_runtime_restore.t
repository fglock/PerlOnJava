use strict;
use warnings;
use Test::More tests => 2;

my ($check_hints, $runtime_hints);

{
    BEGIN { $^H |= 0x04020000 }

    CHECK {
        $check_hints = $^H & 0x00020000;
    }
}

$runtime_hints = $^H & 0x00020000;
is($check_hints, 0, 'compile-time hint bit is restored after its lexical block');
is($runtime_hints, 0, 'runtime hint bit is restored after its lexical block');
