use strict;
use warnings;
use Test::More;

my @warnings;
local $SIG{__WARN__} = sub { push @warnings, $_[0] };
{
    local *record;
    my $declaration = "format record =\nhello\n.\n1;\n";
    ok(eval($declaration), 'first format compiles');
    is_deeply(\@warnings, [], 'first format definition emits no redefine warning');
    ok(defined *record{FORMAT}, 'first declaration installs the format');

    ok(eval($declaration), 'a second declaration of the same format compiles');
    is(scalar @warnings, 1, 'redefining a format warns exactly once');
    like($warnings[0], qr/Format record redefined/, 'second declaration reports the format name');
    @warnings = ();

    no warnings 'redefine';
    ok(eval($declaration), 'format can be redefined with redefine warnings disabled');
    is_deeply(\@warnings, [], 'lexically disabling redefine silences that warning');
}
ok(!defined *record{FORMAT}, 'local glob restores the absent format');
{
    local *twice;
    my $declarations = "format twice =\nold\n.\nformat twice =\nnew\n.\n1;\n";
    ok(eval($declarations), 'two formats can be declared in one eval');
    is(scalar @warnings, 1, 'two declarations in one eval also warn exactly once');
    @warnings = ();

    my $previous = *twice{FORMAT};
    use warnings FATAL => 'redefine';
    ok(!eval("format twice =\nfatal\n.\n1;\n"), 'fatal redefine fails during compilation');
    like($@, qr/Format twice redefined/, 'fatal redefine is reported as an exception');
    is_deeply(\@warnings, [], 'fatal redefine does not invoke the warning handler');
    is(*twice{FORMAT}, $previous, 'fatal redefinition preserves the previous format');
}
{
    ok(eval("format STDOUT =\nfirst explicit default\n.\n1;\n"), 'first explicit default format compiles');
    is_deeply(\@warnings, [], 'implicit STDOUT placeholder is not a declaration');
}
sub call_format_definition {
    format sub_record =
line
.
    return 'called';
}
is(call_format_definition(), 'called', 'subroutine containing format can be called');
is(call_format_definition(), 'called', 'subroutine containing format can be called again');
is_deeply(\@warnings, [], 'executing a subroutine does not redeclare its format');

done_testing;
