use strict;
use warnings;
use File::Spec;
use File::Temp qw(tempdir);
use Test::More;

my $lib = File::Spec->catdir('src', 'main', 'perl', 'lib');
my $pref_source = File::Spec->catfile(
    $lib, 'PerlOnJava', 'CpanDistroprefs', 'Mojolicious-9.57.yml');
my $patch_source = File::Spec->catfile(
    $lib, 'PerlOnJava', 'CpanPatches', 'Mojolicious-9.57',
    'SkipNoForkLogTest.patch');

ok(-f $pref_source, 'Mojolicious 9.57 distropref is bundled');
ok(-f $patch_source, 'Mojolicious 9.57 fork patch is bundled');

my $home = tempdir(CLEANUP => 1);
{
    local $ENV{PERLONJAVA_HOME} = $home;
    local @INC = ($lib, @INC);
    delete $INC{'CPAN/Config.pm'};
    require CPAN::Config;
}

my $pref_copy = File::Spec->catfile(
    $home, 'cpan', 'prefs', 'Mojolicious-9.57.yml');
my $patch_copy = File::Spec->catfile(
    $home, 'cpan', 'patches', 'Mojolicious-9.57',
    'SkipNoForkLogTest.patch');

ok(-f $pref_copy, 'CPAN bootstrap installs the Mojolicious 9.57 distropref');
ok(-f $patch_copy, 'CPAN bootstrap installs the Mojolicious 9.57 patch');

open my $patch_fh, '<', $patch_copy or die "$patch_copy: $!";
local $/;
my $patch_text = <$patch_fh>;
like($patch_text, qr/d_fork.*d_pseudofork/s,
    'patch skips the forked subtest only when neither fork mode is available');
like($patch_text, qr/NO_COLOR/,
    'patch keeps explicit color assertions independent of the inherited environment');

done_testing;
