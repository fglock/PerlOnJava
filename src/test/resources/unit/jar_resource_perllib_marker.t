use strict;
use warnings;
use Test::More;
use Config ();
use Cwd ();
use File::Path ();
use File::Spec ();
use File::Temp ();

my $canonical = 'jar-resource:/PERL5LIB';
my $legacy = 'jar:PERL5LIB';
package File::Copy;
our $PERLONJAVA_LEGACY_SENTINEL;
package main;
my $is_perlonjava = grep { $_ eq $canonical || $_ eq $legacy } @INC;

SKIP: {
    skip 'embedded JAR resource paths are PerlOnJava-specific', 16
        unless $is_perlonjava;

    is_deeply([grep { $_ eq $canonical } @INC], [$canonical],
        'PerlOnJava emits the canonical PERL5LIB resource marker');
    is($Config::Config{installprivlib}, $canonical,
        'Config reports the canonical PERL5LIB resource marker');

    my $module_path = "$canonical/Text/ParseWords.pm";
    ok(-f $module_path, 'new resource marker works with file tests');
    like($module_path, qr{\A\Q$canonical\E/},
        'new resource marker uses a rooted virtual path');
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
    my $sentinel_root = File::Temp::tempdir(CLEANUP => 1);
    my $sentinel_dir = File::Spec->catdir($sentinel_root, 'File');
    File::Path::make_path($sentinel_dir);
    my $sentinel_module = File::Spec->catfile($sentinel_dir, 'Copy.pm');
    open my $sentinel_fh, '>', $sentinel_module or die "open $sentinel_module: $!";
    print {$sentinel_fh} "package File::Copy;\nour \$PERLONJAVA_LEGACY_SENTINEL = 1;\n1;\n";
    close $sentinel_fh or die "close $sentinel_module: $!";
    delete $INC{'File/Copy.pm'};
    my $legacy_required = eval {
        local @INC = ($legacy, $sentinel_root);
        require File::Copy;
        1;
    };
    ok($legacy_required, 'require still accepts the legacy marker')
        or diag $@;
    is($INC{'File/Copy.pm'}, "$canonical/File/Copy.pm",
        'legacy @INC marker takes precedence and canonicalizes %INC');
    ok(!$File::Copy::PERLONJAVA_LEGACY_SENTINEL,
        'later filesystem @INC entry does not override the bundled module');

    delete $INC{'Pod/Usage.pm'};
    my $prefixed_jar_inc = $sentinel_root . ($^O eq 'MSWin32' ? '\\' : '/')
        . $canonical . '/Pod';
    my $prefixed_required = eval {
        local @INC = ($prefixed_jar_inc);
        require Pod::Usage;
        1;
    };
    ok($prefixed_required, 'require accepts a host-prefixed nested resource path')
        or diag $@;
    is($INC{'Pod/Usage.pm'}, "$canonical/Pod/Usage.pm",
        'host-prefixed nested resource path records the canonical %INC path');

    delete $INC{'Pod/Usage.pm'};
    my $windows_jar_inc = $sentinel_root . '\\jar-resource:\\PERL5LIB\\Pod';
    my $windows_required = eval {
        local @INC = ($windows_jar_inc);
        require Pod::Usage;
        1;
    };
    ok($windows_required, 'require accepts a Windows-shaped host-prefixed resource path')
        or diag $@;
    is($INC{'Pod/Usage.pm'}, "$canonical/Pod/Usage.pm",
        'Windows-shaped resource path records canonical %INC');
}

done_testing();
