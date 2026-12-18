use strict;
use warnings;

use Cwd qw(getcwd);
use File::Path qw(make_path);
use File::Spec;
use File::Temp qw(tempdir);
use FindBin;
use Test::More;

my $root = File::Spec->rel2abs(
    File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
my $runner = File::Spec->catfile(
    $root, 'dev', 'tools', 'perl_test_runner.pl');
my $temporary = tempdir(CLEANUP => 1);
my $fake_jperl = File::Spec->catfile($temporary, 'fake-jperl');
my $order_file = File::Spec->catfile($temporary, 'launch-order.txt');
my $normal_test = File::Spec->catfile($temporary, 'unit', 'short.t');
my $nonzero_exit_test = File::Spec->catfile($temporary, 'unit', 'nonzero-exit.t');
my $chdir_test = File::Spec->catfile($temporary, 'unit', 'chdir.t');
my $project_unit_test = File::Spec->catfile(
    $temporary, qw(src test resources unit nested-chdir.t));
my $deep_chdir = File::Spec->catdir(
    $temporary, qw(chdir deep nested working directory levels));
my $heavy_test = File::Spec->catfile(
    $temporary, 'perl5_t', 't', 're', 'pat_psycho.t');

make_path(File::Spec->catdir($temporary, 'unit'));
make_path(File::Spec->catdir($temporary, qw(src test resources unit)));
make_path(File::Spec->catdir($temporary, 'perl5_t', 't', 're'));
make_path($deep_chdir);
write_file($normal_test, "# fake normal test\n");
write_file($nonzero_exit_test, "# fake test exits unsuccessfully after TAP\n");
write_file($chdir_test, <<'CHDIR_TEST');
use strict;
use warnings;

my $test_path = $0;
my $available_before_chdir = -f $test_path;
chdir $ENV{RUNNER_VERIFY_CHDIR_PATH} or die "cannot chdir: $!\n";
my $available_after_chdir = -f $test_path;
print "1..1\n";
if ($available_before_chdir && !$available_after_chdir) {
    print "ok 1 - relative test path follows Perl \$0 semantics\n";
} else {
    print "not ok 1 - relative test path follows Perl \$0 semantics\n";
}
CHDIR_TEST
write_file($project_unit_test, <<'PROJECT_UNIT_TEST');
use strict;
use warnings;

my $test_path = $0;
my $available_before_chdir = -f $test_path;
chdir $ENV{RUNNER_VERIFY_CHDIR_PATH} or die "cannot chdir: $!\n";
my $available_after_chdir = -f $test_path;
print "1..1\n";
if ($available_before_chdir && $available_after_chdir) {
    print "ok 1 - project unit test path remains usable after chdir\n";
} else {
    print "not ok 1 - project unit test path remains usable after chdir\n";
}
PROJECT_UNIT_TEST
write_file($heavy_test, "# fake heavy test\n");
write_file($fake_jperl, <<'FAKE_JPERL');
#!/usr/bin/env perl
use strict;
use warnings;
use File::Spec;

if ($ENV{RUNNER_VERIFY_CHDIR_PATH}) {
    open my $path_fh, '>>', $ENV{RUNNER_ORDER_FILE}
        or die "cannot open launch-order file: $!\n";
    print {$path_fh} "$ARGV[0]\n";
    close $path_fh;
    exec $^X, $ARGV[0];
    die "cannot execute standard Perl for the path-semantics fixture: $!\n";
}

open my $fh, '>>', $ENV{RUNNER_ORDER_FILE}
    or die "cannot open launch-order file: $!\n";
print {$fh} "$ARGV[0]\n";
close $fh;
print "1..1\nok 1 - fake semantic result\n";
exit 2 if $ARGV[0] =~ /nonzero-exit/;
FAKE_JPERL
chmod 0755, $fake_jperl or die "chmod $fake_jperl failed: $!";

local $ENV{RUNNER_ORDER_FILE} = $order_file;
open my $command, '-|', $^X, $runner,
    '--jperl', $fake_jperl,
    '--strict-exit',
    '--jobs', '1',
    '--timeout', '10',
    $normal_test,
    $heavy_test
    or die "cannot start test runner: $!";
my $runner_output = do { local $/; <$command> };
ok(close $command, 'weighted runner integration fixture passes')
    or diag($runner_output // '');

open my $order_fh, '<', $order_file
    or die "cannot read $order_file: $!";
chomp(my @launch_order = <$order_fh>);
close $order_fh;

is(scalar(@launch_order), 2, 'both fake files ran');
like($launch_order[0], qr{pat_psycho\.t$},
    'known long-running file launches before earlier ordinary input');
like($launch_order[1], qr{short\.t$},
    'ordinary file launches after the heavy file at budget one');

my $relative_chdir_test = File::Spec->abs2rel($chdir_test, getcwd());
{
    local $ENV{RUNNER_VERIFY_CHDIR_PATH} = $deep_chdir;
    open my $chdir_command, '-|', $^X, $runner,
        '--jperl', $fake_jperl,
        '--strict-exit',
        '--jobs', '1',
        '--timeout', '10',
        $relative_chdir_test
        or die "cannot start chdir-path test runner: $!";
    my $chdir_output = do { local $/; <$chdir_command> };
    ok(close $chdir_command,
        'runner keeps Perl relative-path semantics after the test changes cwd')
        or diag($chdir_output // '');
    open my $path_order, '<', $order_file
        or die "cannot read $order_file: $!";
    my @path_launches = <$path_order>;
    close $path_order;
    chomp @path_launches;
    ok(!File::Spec->file_name_is_absolute($path_launches[-1]),
        'runner passes a relative test script path to the launcher');
}

{
    local $ENV{RUNNER_VERIFY_CHDIR_PATH} = $deep_chdir;
    my $original_dir = getcwd();
    chdir $temporary or die "cannot chdir to fixture repository: $!";
    open my $project_unit_command, '-|', $^X, $runner,
        '--jperl', $fake_jperl,
        '--strict-exit',
        '--jobs', '1',
        '--timeout', '10',
        File::Spec->abs2rel($project_unit_test, $temporary)
        or die "cannot start project-unit path runner: $!";
    my $project_unit_output = do { local $/; <$project_unit_command> };
    ok(close $project_unit_command,
        'project unit test remains addressable after chdir')
        or diag($project_unit_output // '');
    open my $path_order, '<', $order_file
        or die "cannot read $order_file: $!";
    my @path_launches = <$path_order>;
    close $path_order;
    chomp @path_launches;
    ok(File::Spec->file_name_is_absolute($path_launches[-1]),
        'runner passes an absolute path for project unit tests');
    chdir $original_dir or die "cannot restore cwd: $!";
}

open my $nonzero_command, '-|', $^X, $runner,
    '--jperl', $fake_jperl,
    '--strict-exit',
    '--jobs', '1',
    '--timeout', '10',
    $nonzero_exit_test
    or die "cannot start nonzero-exit test runner: $!";
my $nonzero_output = do { local $/; <$nonzero_command> };
ok(!close($nonzero_command),
    'strict runner rejects a nonzero child exit after all assertions pass');
like($nonzero_output, qr/Errors:\s+1/,
    'nonzero post-TAP exit is counted as a file error');

done_testing;

sub write_file {
    my ($path, $contents) = @_;
    open my $fh, '>', $path or die "cannot write $path: $!";
    print {$fh} $contents;
    close $fh or die "cannot close $path: $!";
}
