use strict;
use warnings;

use Cwd qw(getcwd);
use File::Path qw(make_path);
use File::Spec;
use File::Temp qw(tempdir);
use FindBin;
use Test::More;

my $makefile = File::Spec->rel2abs(
    File::Spec->catfile($FindBin::Bin, qw(.. .. .. Makefile))
);

sub run_compatibility_check {
    my ($java_version, $initial_gradle) = @_;
    my $root = tempdir(CLEANUP => 1);
    my $bin = File::Spec->catdir($root, 'bin');
    my $home = File::Spec->catdir($root, 'home');
    my $wrapper_dir = File::Spec->catdir($root, 'gradle', 'wrapper');
    make_path($bin, $home, $wrapper_dir);

    my $java = File::Spec->catfile($bin, 'java');
    open my $java_fh, '>', $java or die "open $java: $!";
    print {$java_fh} "#!/bin/sh\nprintf '%s\\n' 'openjdk version \"$java_version\"' >&2\n";
    close $java_fh or die "close $java: $!";
    chmod 0755, $java or die "chmod $java: $!";

    my $wrapper = File::Spec->catfile($wrapper_dir, 'gradle-wrapper.properties');
    open my $wrapper_fh, '>', $wrapper or die "open $wrapper: $!";
    print {$wrapper_fh}
        "distributionUrl=https\\://services.gradle.org/distributions/gradle-$initial_gradle-bin.zip\n";
    close $wrapper_fh or die "close $wrapper: $!";

    my $cwd = getcwd();
    my $status;
    {
        local $ENV{PATH} = "$bin:$ENV{PATH}";
        local $ENV{HOME} = $home;
        chdir $root or die "chdir $root: $!";
        $status = system('make', '-f', $makefile, 'check-java-gradle');
        chdir $cwd or die "chdir $cwd: $!";
    }

    open my $result_fh, '<', $wrapper or die "open $wrapper: $!";
    local $/;
    my $contents = <$result_fh>;
    close $result_fh;
    return ($status, $contents);
}

for my $case (
    ['25.0.1', '8.14.3', '9.1.0'],
    ['26.0.1', '9.1.0', '9.4.0'],
    ['27.0.1', '9.6.1', '9.8.0'],
) {
    my ($java, $initial, $expected) = @$case;
    my ($status, $wrapper) = run_compatibility_check($java, $initial);
    is($status, 0, "check-java-gradle accepts Java $java");
    like($wrapper, qr/gradle-\Q$expected\E-bin\.zip/,
        "Java $java selects the Gradle $expected minimum");
}

done_testing();
