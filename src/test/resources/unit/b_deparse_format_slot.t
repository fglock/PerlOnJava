use strict;
use warnings;
use B ();
use B::Deparse ();
use File::Temp qw(tempfile);
use Scalar::Util qw(refaddr reftype);
use Test::More;

our $format_name = 'Ada';
our $format_unused;
format DeparseSource =
Name: @<<<<
$format_name
# A comment is not a picture line.
Footer
.

format DeparseEmpty =
.

{
    no strict;
    no warnings;
    format DeparsePlain =
Name: @<<<<
$format_name
Footer
.
}

my $absent = B::svref_2object(\*format_unused)->FORM;
is(ref($absent), 'B::SPECIAL', 'a glob without a format exposes the null B slot');

my $format = B::svref_2object(\*DeparseSource)->FORM;
my $direct = B::svref_2object(*DeparseSource{FORMAT});
is(ref($format), 'B::FM', 'a defined format slot exposes a B::FM');
is(ref($direct), 'B::FM', 'a direct format reference has the same B class');
is($format->GV->NAME, 'DeparseSource', 'a format knows its defining glob name');
is(reftype($format->object_2svref), 'FORMAT', 'the B::FM wrapper recovers the original format reference');
is(refaddr($format->object_2svref), refaddr($direct->object_2svref),
    'slot and direct introspection preserve format identity');

my $formatter = B::Deparse->new('-si2');
my $raw = $formatter->deparse_format($format);
like($raw, qr/\A\fName: \@<<<<\n/, 'raw format deparse marks picture lines for literal indentation');
my $body = $formatter->indent($raw);
is($body, "Name: \@<<<<\nuse warnings;\nuse strict;\n; \$main::format_name\nFooter\n.",
    'format deparse retains the picture, lexical pragmas, argument and terminator');

my $empty = B::svref_2object(\*DeparseEmpty)->FORM;
is($formatter->indent($formatter->deparse_format($empty)), '.', 'an empty format has only its terminator');

my $quiet_format = B::svref_2object(\*DeparsePlain)->FORM;
is($formatter->indent($formatter->deparse_format($quiet_format)),
    "Name: \@<<<<\nno warnings;\n; \$format_name\nFooter\n.",
    'explicit warning suppression is retained');

my ($source, $source_name) = tempfile(SUFFIX => '.pl', UNLINK => 1);
print {$source} <<'FORMAT';
format DeparseUnadorned =
Name: @<<<<
$format_name
Footer
.
1;
FORMAT
close $source or die "close $source_name: $!";
my $loaded = do $source_name;
die $@ || $! unless $loaded;
is(*DeparseUnadorned{NAME}, 'DeparseUnadorned', 'the file-backed format has its original glob name');
my $plain_format = B::svref_2object(\*DeparseUnadorned)->FORM;
my $plain = $formatter->indent($formatter->deparse_format($plain_format));
is($plain, "Name: \@<<<<\n\$format_name\nFooter\n.",
    'a format without lexical pragmas deparses directly to its source');

my $compiled = eval "format DeparseRestored =\n$plain\n1;\n";
ok($compiled, 'the restored format compiles') or diag $@;
my ($out) = tempfile();
my $previous = select $out;
my $wrote;
{
    local $~ = 'DeparseRestored';
    $wrote = write;
}
select $previous;
ok($wrote, 'the restored format writes its bound argument');
seek $out, 0, 0 or die "seek: $!";
is(do { local $/; <$out> }, "Name: Ada\nFooter\n",
    'the restored format produces the original output');

done_testing;
