use strict;
use warnings;
use File::Spec;
use File::Temp qw(tempdir);
use Test::More;

my $lib = File::Spec->catdir('src', 'main', 'perl', 'lib');
my $pref_source = File::Spec->catfile(
    $lib, 'PerlOnJava', 'CpanDistroprefs', 'Mojolicious-9.54.yml');
my $patch_source = File::Spec->catfile(
    $lib, 'PerlOnJava', 'CpanPatches', 'Mojolicious-9.54',
    'SkipNoForkAssetTest.patch');

ok(-f $pref_source, 'Mojolicious 9.54 distropref is bundled');
ok(-f $patch_source, 'Mojolicious 9.54 fork patch is bundled');

my $home = tempdir(CLEANUP => 1);
{
    local $ENV{PERLONJAVA_HOME} = $home;
    local @INC = ($lib, @INC);
    delete $INC{'CPAN/Config.pm'};
    require CPAN::Config;
}

my $pref_copy = File::Spec->catfile(
    $home, 'cpan', 'prefs', 'Mojolicious-9.54.yml');
my $patch_copy = File::Spec->catfile(
    $home, 'cpan', 'patches', 'Mojolicious-9.54',
    'SkipNoForkAssetTest.patch');

ok(-f $pref_copy, 'CPAN bootstrap installs the Mojolicious 9.54 distropref');
ok(-f $patch_copy, 'CPAN bootstrap installs the Mojolicious 9.54 patch');

sub slurp {
    my ($path) = @_;
    open my $fh, '<', $path or die "$path: $!";
    local $/;
    return <$fh>;
}

is(slurp($pref_copy), slurp($pref_source),
    'installed distropref matches the bundled version');
is(slurp($patch_copy), slurp($patch_source),
    'installed patch matches the bundled version');

done_testing;
