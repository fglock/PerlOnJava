use strict;
use warnings;
use CPAN::Meta::YAML;
use File::Spec;
use File::Temp qw(tempdir);
use Test::More;

my $lib = File::Spec->catdir(qw(src main perl lib));
my $home = tempdir(CLEANUP => 1);
{
    local $ENV{PERLONJAVA_HOME} = $home;
    local @INC = ($lib, @INC);
    require CPAN::Config;
}

my $pref_file = File::Spec->catfile($home, qw(cpan prefs Text-Summarizer.yml));
my $patch_file = File::Spec->catfile($home, qw(cpan patches Text-Summarizer ModuleBuildPrerequisite.patch));
is($CPAN::Config->{cpan_home}, File::Spec->catdir($home, 'cpan'),
    'CPAN bootstrap uses the isolated home');
ok(-f $pref_file, 'CPAN bootstrap installs the Text-Summarizer preference');
ok(-f $patch_file, 'CPAN bootstrap installs the Module::Build prerequisite patch');
if (-f $pref_file) {
    my $prefs = CPAN::Meta::YAML->read($pref_file)->[0];
    my $distribution = qr/$prefs->{match}{distribution}/;
    like('F/FA/FAELIN/Text-Summarizer-2.01.tar.gz', $distribution,
        'the preference selects the published 2.01 archive');
    unlike('F/FA/FAELIN/Text-Summarizer-2.02.tar.gz', $distribution,
        'a later release retains its own prerequisite metadata');
    is_deeply($prefs->{patches}, ['Text-Summarizer/ModuleBuildPrerequisite.patch'],
        'the preference uses the bootstrapped patch');
}

SKIP: {
    my $patch = $CPAN::Config->{patch};
    skip 'the configured CPAN patch binary is unavailable', 4
        unless $patch && -x $patch;
    skip 'the prerequisite patch was not installed', 4 unless -f $patch_file;

    my $build = tempdir(CLEANUP => 1);
    write_fixture($build, 'Build.PL', ("\n" x 25) . <<'BUILDER');
        },
    },
    configure_requires => { 'Module::Build' => 2.01 }
);
BUILDER
    write_fixture($build, 'META.json', "{\n" . ("\n" x 14) . <<'JSON');
   "prereqs" : {
      "configure" : {
         "requires" : {
            "Module::Build" : "2.01"
         }
      },
      "runtime" : {
      }
   }
}
JSON
    write_fixture($build, 'META.yml', <<'YAML');
---

author:
  - 'Faelin Landy <faelin.landy@gmail.com>'
build_requires: {}
configure_requires:
  Module::Build: '2.01'
dynamic_config: 1
generated_by: 'Module::Build version 0.421, CPAN::Meta::Converter version 2.143240'
license: perl
YAML
    is(system($patch, '-s', '-p0', '-d', $build, '-i', $patch_file), 0,
        'the release patch applies to all prerequisite declarations');
    for my $file (qw(Build.PL META.json META.yml)) {
        my $name = File::Spec->catfile($build, $file);
        open my $fh, '<', $name or die "Cannot open $name: $!";
        my $text = do { local $/; <$fh> };
        close $fh or die "Cannot close $name: $!";
        like($text, qr/Module::Build['"]?\s*(?:=>|:)\s*['"]?0\.4229\b/,
            "$file uses the author's Module::Build minimum");
    }
}

sub write_fixture {
    my ($dir, $file, $contents) = @_;
    my $name = File::Spec->catfile($dir, $file);
    open my $fh, '>', $name or die "Cannot create $name: $!";
    print {$fh} $contents;
    close $fh or die "Cannot close $name: $!";
}

done_testing;
