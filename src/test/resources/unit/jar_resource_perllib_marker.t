use strict;
use warnings;
use Test::More;
use Config ();
use Cwd ();
use File::Spec ();

my $canonical = 'jar-resource:/PERL5LIB';
my $legacy = 'jar:PERL5LIB';
my $is_perlonjava = grep { $_ eq $canonical || $_ eq $legacy } @INC;

SKIP: {
    skip 'embedded JAR resource paths are PerlOnJava-specific', 11
        unless $is_perlonjava;

    is_deeply([grep { $_ eq $canonical } @INC], [$canonical],
        'PerlOnJava emits the canonical PERL5LIB resource marker');
    is($Config::Config{installprivlib}, $canonical,
        'Config reports the canonical PERL5LIB resource marker');

    my $module_path = "$canonical/Text/ParseWords.pm";
    ok(-f $module_path, 'new resource marker works with file tests');
    ok(File::Spec->file_name_is_absolute($module_path),
        'new resource marker is an absolute Perl path');
    is(Cwd::abs_path($module_path), $module_path,
        'abs_path preserves an existing embedded resource path');

    my $opened = open my $fh, '<', $module_path;
    ok($opened, 'new resource marker opens a bundled file');
    close $fh if $opened;

    delete $INC{'Text/ParseWords.pm'};
    my $required = eval {
        local @INC = ($canonical);
        require Text::ParseWords;
        1;
    };
    ok($required, 'require loads a module through the new marker')
        or diag $@;
    is($INC{'Text/ParseWords.pm'}, "$canonical/Text/ParseWords.pm",
        'require records the canonical path in %INC');

    ok(-f "$legacy/File/Copy.pm",
        'legacy resource marker remains readable');
    my $legacy_required = eval {
        local @INC = ($legacy);
        require File::Copy;
        1;
    };
    ok($legacy_required, 'require still accepts the legacy marker')
        or diag $@;
    is($INC{'File/Copy.pm'}, "$canonical/File/Copy.pm",
        'legacy require load canonicalizes its path in %INC');
}

done_testing();
