use strict;
use warnings;
use Test::More;

# qr{$re}<flags> must preserve the inner Regexp's own flags rather than
# overwriting them with the outer qr// flags.
my $r = qr/ . /x;
my $r2 = qr{$r}msx;

is("$r2", "(?^x: . )", "qr{\$r}msx preserves inner (?^x:...) flags");
ok("t\n" !~ /t$r2/msx, "interpolated \$r2 does not enable /s on inner dot");
ok("t a" =~ /t$r2/msx, "interpolated \$r2 still matches non-newline with /x");

# Case-insensitive outer qr//i must not make case-sensitive inner qr// case-insensitive.
my $cs = qr/abc/;
my $cs2 = qr{$cs}i;
is("$cs2", "(?^:abc)", "qr{\$cs}i preserves inner case-sensitive flags");
ok("ABC" !~ /$cs2/, "qr{\$cs}i does not match uppercase");
ok("abc" =~ /$cs2/, "qr{\$cs}i matches lowercase");

# Case-insensitive inner qr//i must remain case-insensitive.
my $ci = qr/abc/i;
my $ci2 = qr{$ci}m;
is("$ci2", "(?^i:abc)", "qr{\$ci}m preserves inner /i flag");
ok("ABC" =~ /$ci2/, "qr{\$ci}m still matches uppercase");

done_testing();
