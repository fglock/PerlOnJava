use strict;
use warnings;
use Config;
use Cwd qw(getcwd);
use File::Path qw(make_path);
use File::Temp qw(tempdir);
use Test::More;

my $is_perlonjava = $Config{archname} =~ /^java-/;
if ($is_perlonjava) {
    require CPAN::Distribution;
} else {
    require './src/main/perl/lib/PerlOnJava/Process.pm';
    $INC{'PerlOnJava/Process.pm'} = './src/main/perl/lib/PerlOnJava/Process.pm';
    require './src/main/perl/lib/CPAN/Distribution.pm';
}

{
    package Local::GeneratedModuleFrontend;
    sub myprint { 1 }
    sub mywarn  { 1 }
}

my $original_dir = getcwd();
my $build_dir = tempdir(CLEANUP => 1);
chdir $build_dir or die "cannot chdir to $build_dir: $!";

make_path('lib/Local/Generated', '.test-support');
open my $meta, '>', 'META.json' or die "create META.json: $!";
print {$meta} <<'META';
{
  "meta-spec": { "version": "2" },
  "name": "Local-Generated",
  "version": "0.001"
}
META
close $meta or die "close META.json: $!";

open my $config_override, '>', '.test-support/ConfigDisable.pm'
    or die "create ConfigDisable.pm: $!";
print {$config_override} <<'CONFIG';
package ConfigDisable;
use Config ();
my %config = %Config::Config;
untie %Config::Config if tied %Config::Config;
%Config::Config = %config;
$Config::Config{useposix} = '';
$Config::Config{d_sigaction} = '';
1;
CONFIG
close $config_override or die "close ConfigDisable.pm: $!";

open my $makefile_pl, '>', 'Makefile.PL'
    or die "create Makefile.PL: $!";
print {$makefile_pl} <<'MAKEFILE_PL';
use strict;
use warnings;
use Config;
die "unsupported native signal capability\n"
    unless $Config{useposix} && $Config{d_sigaction};
require File::Path;
File::Path::make_path('lib/Local/Generated');
open my $generated, '>', 'lib/Local/Generated/Alarm.pm'
    or die "create generated module: $!";
print {$generated} "package Local::Generated::Alarm; 1;\n";
close $generated or die "close generated module: $!";
require ExtUtils::MakeMaker;
ExtUtils::MakeMaker::WriteMakefile(
    NAME => 'Local::Generated', VERSION => '0.001',
);
MAKEFILE_PL
close $makefile_pl or die "close Makefile.PL: $!";

my @configure_command = ($^X);
push @configure_command, '-I.test-support', '-MConfigDisable' unless $is_perlonjava;
push @configure_command, 'Makefile.PL';
isnt(
    system(@configure_command),
    0,
    'original Makefile.PL exits when the native capability is unavailable',
);
ok(
    !-f 'lib/Local/Generated/Alarm.pm',
    'unsupported configure leaves its generated module absent',
);

{
    no warnings 'once';
    local $CPAN::Frontend = bless {}, 'Local::GeneratedModuleFrontend';
    use warnings 'once';
    my $distribution = bless {}, 'CPAN::Distribution';
    ok(
        $distribution->_try_perlonjava_fallback_pl('perl Makefile.PL'),
        'metadata fallback creates a Makefile after configure failure',
    );
}

ok(
    -f 'lib/Local/Generated/Alarm.pm',
    'fallback reruns Makefile.PL to preserve its generated module',
);

my $make = $Config{make} || 'make';
is(system($make, 'all'), 0, 'fallback Makefile builds the pure-Perl modules');
ok(
    -f 'blib/lib/Local/Generated/Alarm.pm',
    'Makefile stages the generated module for installation',
);

chdir $original_dir or die "cannot restore cwd: $!";
done_testing();
