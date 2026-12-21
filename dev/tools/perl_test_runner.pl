#!/usr/bin/env perl
use strict;
use warnings;
use File::Find;
use File::Path qw(remove_tree);
use File::Spec;
use File::Temp qw(tempdir);
use Time::HiRes qw(time);
use Getopt::Long qw(Configure GetOptions);
use JSON::PP;
use Data::Dumper;
use POSIX qw(WNOHANG WIFEXITED WEXITSTATUS WIFSIGNALED WTERMSIG setsid);
use Text::ParseWords qw(shellwords);
use Config ();
use FindBin qw($Bin);
use lib "$Bin/lib";
use PerlTestRunner::Scheduler qw(
    effective_weight
    next_runnable_index
    profile_for_test
    scheduling_priority
    duration_priority
);
use PerlTestRunner::Timeouts qw(timeout_for_runner_test);
use PerlTestRunner::Paths qw(module_distribution_root);

# PerlOnJava Test Runner
# Runs standard Perl tests against PerlOnJava and analyzes results

my $jperl_path = './jperl';
my $timeout = 300; # Default to 300 seconds
my $jobs = 5;     # Default to 5 parallel jobs
my $cpu_heavy_jobs;
my $output_file;
my $help;
my $strict_exit = 0;

Configure(qw(no_auto_abbrev no_ignore_case no_getopt_compat));
reject_duplicate_long_options(\@ARGV);
GetOptions(
    'jperl=s'   => \$jperl_path,
    'timeout=f' => \$timeout,
    'jobs|j=i'  => \$jobs,
    'cpu-heavy-jobs=i' => \$cpu_heavy_jobs,
    'output=s'  => \$output_file,
    'strict-exit!' => \$strict_exit,
    'help'      => \$help,
) or die "Error in command line arguments\n";

if ($help || @ARGV < 1) {
    print_usage();
    exit($help ? 0 : 1);
}

die "Error: --jobs must be a positive integer\n" unless $jobs > 0;

# Accept either a directory or a specific .t file, or multiple directories
my $test_dir = '.';
my @test_files;

for my $test_path (@ARGV) {
    if (-f $test_path && $test_path =~ /\.t$/) {
        # Single test file
        if (is_excluded_test_file($test_path)) {
            print "Excluding unsupported test file: $test_path\n";
            next;
        }
        push @test_files, $test_path;
        print "Adding test file: $test_path\n";
    } elsif (-d $test_path) {
        # Directory of tests
        print "Finding test files in $test_path...\n";
        push @test_files, find_test_files($test_path);
    } else {
        die "Error: '$test_path' is not a valid test directory or .t file\n";
    }
}

die "Error: No test files found\n" unless @test_files;
die "Error: --jobs must be at least 1\n" unless $jobs >= 1;
die "Error: --cpu-heavy-jobs must be between 1 and 3\n"
    if defined($cpu_heavy_jobs)
        && ($cpu_heavy_jobs < 1 || $cpu_heavy_jobs > 3);

unless (-x $jperl_path) {
    die "Error: jperl not found or not executable at '$jperl_path'\n";
}

# Global state
my %results;
my %summary = (
    pass => 0, fail => 0, error => 0, timeout => 0, incomplete => 0,
    total_ok => 0, total_not_ok => 0, total_tests => 0,
    total_skipped => 0, total_todo => 0
);
my %feature_impact;

# Feature patterns for analysis
my %feature_patterns = (
    'regex' => [qw(regex regular.expression pattern.match qr m\/ s\/)],
    'references' => [qw(reference ref. arrayref hashref scalarref \\@ \\% \\$)],
    'objects' => [qw(bless ->new package.*:: \@ISA object method class)],
    'modules' => [qw(use.+ require.+ import module package)],
    'file_io' => [qw(open. close. print.+\w+ <\w+> file.handle filehandle)],
    'eval' => [qw(eval\{ eval\" eval. string.eval)],
    'closures' => [qw(sub\{ closure anonymous.sub lexical.closure)],
    'tie' => [qw(tie\s+ TIEHASH TIEARRAY TIESCALAR tied)],
    'formats' => [qw(format\s+\w+ write. formline)],
    'special_vars' => [qw(\$\$ \$! \$\? \$@ %ENV special.variable)],
    'subroutines' => [qw(sub\s+\w+ subroutine function.call \&\w+)],
    'arrays' => [qw(\@\w+ array push pop shift unshift splice)],
    'hashes' => [qw(%\w+ hash keys. values. each.)],
    'control_flow' => [qw(goto next last redo continue)],
    'prototypes' => [qw(prototype sub.*. function.prototype)],
);

my $total_files = @test_files;
my @indexed_tests = map {
    +{
        test_file => $test_files[$_],
        test_index => $_ + 1,
        profile => profile_for_test($test_files[$_]),
    }
} 0 .. $#test_files;
my $heavy_count = grep { $_->{profile}{class} eq 'heavy' } @indexed_tests;
@indexed_tests = sort {
       scheduling_priority($a->{profile}) <=> scheduling_priority($b->{profile})
    || duration_priority($a->{test_file}) <=> duration_priority($b->{test_file})
    || $a->{test_index} <=> $b->{test_index}
} @indexed_tests;

print "Found $total_files test files\n";
print "Running tests with $jperl_path (${jobs}-unit resource budget, "
    . "${timeout}s base timeout; $heavy_count weighted heavy, "
    . "all tests share the scheduling budget)\n";
print "-" x 60, "\n";

# Use one scheduling plan for the complete corpus. Ordinary tests consume one
# unit and heavy semantic fixtures consume more. Stable longest-first classes
# start known slow work early, then use the more uniform ordinary files to fill
# the remaining resource budget.
if (defined $cpu_heavy_jobs) {
    my $cpu_heavy_count = grep {
        requires_cpu_heavy_slot($_->{test_file})
    } @indexed_tests;
    print "Running tests with $jperl_path (${jobs} ordinary jobs, ${timeout}s base timeout; "
        . "$cpu_heavy_count CPU-heavy tests use ${cpu_heavy_jobs} jobs within the shared scheduler)\n";
    run_tests_shared_resources(
        \@indexed_tests, $test_dir, $jobs, $cpu_heavy_jobs, $total_files,
    );
} else {
    print "Running tests with $jperl_path (${jobs}-unit resource budget, "
        . "${timeout}s base timeout; $heavy_count weighted heavy, "
        . "all tests share the scheduling budget)\n";
    run_tests_weighted(\@indexed_tests, $test_dir, $jobs, $total_files);
}

print "-" x 60, "\n";
print_summary();
print_feature_impact();

if ($output_file) {
    save_results($output_file);
}

if ($strict_exit
        && ($summary{fail} || $summary{error} || $summary{timeout}
            || $summary{incomplete})) {
    exit 1;
}

# Subroutines

sub reject_duplicate_long_options {
    my ($arguments) = @_;
    my %seen;
    for my $argument (@$arguments) {
        next unless $argument =~ /\A--([^=]+)(?:=|\z)/;
        my $name = $1;
        $name = 'strict-exit' if $name eq 'no-strict-exit';
        die "Duplicate option --$name\n" if $seen{$name}++;
    }
}

sub shell_quote {
    my ($value) = @_;
    $value =~ s/'/'"'"'/g;
    return "'$value'";
}

sub find_test_files {
    my ($dir) = @_;
    my @files;

    find(sub {
        return unless /\.t$/;
        return if is_excluded_test_file($File::Find::name);
        push @files, $File::Find::name;
    }, $dir);

    return sort @files;
}

sub is_excluded_test_file {
    my ($path) = @_;

    # These imported tests exercise Perl 5's native Win32 port (NTFS,
    # junctions, cmd.exe, pseudo-fork, and Win32 APIs), rather than the
    # portable Perl behavior that PerlOnJava's core-suite result measures.
    # Keep the upstream source available for reference, but do not run it as
    # part of the PerlOnJava compatibility corpus, even when named directly.
    $path =~ s{\\}{/}g;
    return 1 if $path =~ m{(?:^|/)perl5_t/t/win32(?:/|$)};

    # These core tests exercise Perl 5's native XS::APItest extension and
    # C-level value-stack/MARK behavior.  PerlOnJava has no XS ABI, and the
    # tests also require impractical multi-gigabyte allocations, so they are
    # not portable compatibility tests.  Keep the upstream sources available
    # for reference, but exclude them even when named directly.
    return 1 if $path =~ m{(?:^|/)perl5_t/t/bigmem/(?:stack|stack_over)\.t$};

    # This imported microbenchmark enforces host-relative throughput thresholds.
    # Its result varies with the host JVM and CPU rather than Perl compatibility,
    # so retain its source for reference but exclude it from UAT, even by name.
    return 1 if $path =~ m{(?:^|/)perl5_t/t/benchmark/gh7094-speed-up-keys-on-empty-hash\.t$};

    # These imported performance tests inspect Perl 5's native optree through
    # B::walkoptree and B's compile-time opcode flag constants. PerlOnJava's
    # B module is intentionally a runtime metadata shim, not a native optree
    # implementation, so these tests do not measure a supported surface.
    # Keep the upstream sources available for reference, but exclude them from
    # the compatibility corpus even when named directly.
    return 1 if $path =~ m{(?:^|/)perl5_t/t/perf/(?:opcount|optree)\.t$};

    return 0;
}

sub run_tests_shared_resources {
    my ($test_files, $test_dir, $ordinary_jobs, $cpu_heavy_jobs, $total_files) = @_;
    my %children;
    my @test_queue = @$test_files;
    my ($active_ordinary, $active_cpu_heavy) = (0, 0);
    local $SIG{CHLD} = 'DEFAULT';

    while (%children || @test_queue) {
        # The legacy CPU-heavy cap is a concurrent resource limit, never a
        # phase barrier. Admit the long CPU-heavy work first, then immediately
        # fill ordinary capacity so no fixture waits for an unrelated class to
        # drain.
        while ($active_cpu_heavy < $cpu_heavy_jobs) {
            my $queue_index = next_resource_index(\@test_queue, 1);
            last unless defined $queue_index;
            $test_queue[$queue_index]{resource_class} = 'cpu-heavy';
            start_test_job(\@test_queue, \%children, $total_files, $queue_index);
            $active_cpu_heavy++;
        }
        while ($active_ordinary < $ordinary_jobs) {
            my $queue_index = next_resource_index(\@test_queue, 0);
            last unless defined $queue_index;
            $test_queue[$queue_index]{resource_class} = 'ordinary';
            start_test_job(\@test_queue, \%children, $total_files, $queue_index);
            $active_ordinary++;
        }

        for my $pid (keys %children) {
            my $res = waitpid($pid, WNOHANG);
            if ($res > 0) {
                my $test_info = delete $children{$pid};
                process_test_result($test_info, $test_dir);
                $active_cpu_heavy-- if $test_info->{resource_class} eq 'cpu-heavy';
                $active_ordinary-- if $test_info->{resource_class} eq 'ordinary';
            } elsif ($res < 0) {
                warn "Warning: Lost track of child $pid\n";
                my $test_info = delete $children{$pid};
                $active_cpu_heavy-- if $test_info->{resource_class} eq 'cpu-heavy';
                $active_ordinary-- if $test_info->{resource_class} eq 'ordinary';
            }
        }
        select(undef, undef, undef, 0.05) if %children;
    }
}

sub next_resource_index {
    my ($test_queue, $cpu_heavy) = @_;
    for my $index (0 .. $#$test_queue) {
        return $index if requires_cpu_heavy_slot($test_queue->[$index]{test_file})
            == $cpu_heavy;
    }
    return;
}

sub run_tests_weighted {
    my ($test_files, $test_dir, $budget, $total_files) = @_;
    my %children;
    my @test_queue = @$test_files;
    my $active_weight = 0;

    # Don't use SIGCHLD handler - we'll poll instead
    local $SIG{CHLD} = 'DEFAULT';

    while (%children || @test_queue) {
        while (@test_queue) {
            my $queue_index = next_runnable_index(
                \@test_queue,
                $budget,
                $active_weight,
                scalar(keys %children),
            );
            last unless defined $queue_index;

            my $test = $test_queue[$queue_index];
            my $profile = $test->{profile};
            my $weight = effective_weight($profile, $budget);
            $test->{scheduler_weight} = $weight;
            start_test_job(
                \@test_queue,
                \%children,
                $total_files,
                $queue_index,
            );
            $active_weight += $weight;
        }

        # Check for completed children
        my @pids = keys %children;
        for my $pid (@pids) {
            my $res = waitpid($pid, WNOHANG);
            if ($res > 0) {
                # Child has exited
                my $test_info = delete $children{$pid};
                $active_weight -= $test_info->{scheduler_weight};
                process_test_result($test_info, $test_dir);
            } elsif ($res < 0) {
                # Error - child doesn't exist
                warn "Warning: Lost track of child $pid\n";
                my $test_info = delete $children{$pid};
                $active_weight -= $test_info->{scheduler_weight};
            }
        }

        # Only sleep if we still have children running
        if (%children) {
            select(undef, undef, undef, 0.05);  # Short sleep
        }
    }
}

sub process_test_result {
    my ($test_info, $test_dir) = @_;

    # Each child writes one JSON blob to a path keyed by its PID — no fragile
    # glob+scan of /tmp across parallel forks (would mis-assign results under
    # load when multiple temp files coexist or decode attempts leave stale refs).
    my $child_pid = $test_info->{child_pid};
    my $result_path = "/tmp/perl_test_runner_result_$child_pid";
    my $result_data;
    if (defined $child_pid && -f $result_path && open my $fh, '<', $result_path) {
        local $/;
        my $json_data = <$fh>;
        close $fh;
        unlink $result_path;
        eval {
            $result_data = JSON::PP->new->utf8->decode($json_data);
            1;
        };
        $result_data = undef unless $result_data;
    }

    # Fallback if we couldn't read the result
    unless ($result_data) {
        $result_data = {
            test_file => $test_info->{test_file},
            test_index => $test_info->{test_index},
            result => {
                status => 'error',
                ok_count => 0, not_ok_count => 0, total_tests => 0,
                skip_count => 0, todo_count => 0,
                errors => ['Failed to get test result'], missing_features => []
            }
        };
    }

    my $test_file = $result_data->{test_file};
    my $test_index = $result_data->{test_index};
    my $result = $result_data->{result};

    my $rel_path = File::Spec->abs2rel($test_file, $test_dir);
    my $duration = time() - $test_info->{start_time};

    $result->{duration} = sprintf("%.2f", $duration);
    $result->{file} = $rel_path;
    $results{$rel_path} = $result;

    # Update summary
    $summary{$result->{status}}++;
    $summary{total_ok} += $result->{ok_count};
    $summary{total_not_ok} += $result->{not_ok_count};
    $summary{total_tests} += $result->{total_tests};
    $summary{total_skipped} += $result->{skip_count} || 0;
    $summary{total_todo} += $result->{todo_count} || 0;

    # Track feature impact
    for my $feature (@{$result->{missing_features}}) {
        push @{$feature_impact{$feature}}, $rel_path;
    }

    # Print result
    my %status_chars = (
        pass => '✓', fail => '✗', error => '!', timeout => 'T', incomplete => 'I'
    );
    my $char = $status_chars{$result->{status}} || '?';

    printf "[%3d/%d] %s", $test_index, $total_files, $rel_path;
    print " " x (50 - length($rel_path)) if length($rel_path) < 50;
    printf " ... %s %d/%d ok (%.2fs)\n",
        $char, $result->{ok_count}, $result->{total_tests}, $duration;
    if ($result->{status} ne 'pass' && defined $result->{failure_output}) {
        print "----- captured output: $rel_path -----\n";
        print $result->{failure_output};
        print "\n" unless $result->{failure_output} =~ /\n\z/;
        print "----- end captured output -----\n";
    }
}

# Single, clean run_single_test function
sub run_single_test {
    my ($test_file) = @_;

    # Resolve the selected launcher before any test-specific chdir. This exact
    # absolute path is also used by private overlays for literal #!./perl.
    my $old_dir = File::Spec->rel2abs('.');
    my $abs_jperl = File::Spec->rel2abs($jperl_path, $old_dir);

    # Core thread distributions assume their own build-directory cwd.  In
    # particular, threads and threads-shared resolve ../../t/test.pl when
    # PERL_CORE is set, while Thread-Queue and Thread-Semaphore load their
    # pure-Perl implementation from the distribution's lib directory.  Keep
    # the upstream tests unchanged and reproduce that layout here.
    my $thread_distribution_root;
    my $thread_distribution_uses_core = 0;
    if ($test_file =~ m{^(perl5/dist/(threads|threads-shared))/t/}) {
        $thread_distribution_root = $1;
        $thread_distribution_uses_core = 1;
    } elsif ($test_file =~ m{^(perl5/dist/(?:Thread-Queue|Thread-Semaphore))/t/}) {
        $thread_distribution_root = $1;
    }

    local $ENV{PERL_CORE} = $thread_distribution_uses_core ? 1 : $ENV{PERL_CORE};
    local $ENV{PERL5LIB} = $ENV{PERL5LIB};
    my @test_lib_dirs;
    if ($test_file =~ m{(?:^|[\\/])src[\\/]test[\\/]resources[\\/]unit[\\/]}) {
        push @test_lib_dirs, File::Spec->rel2abs('src/test/resources/unit/lib', $old_dir);
    }
    if ($thread_distribution_root && !$thread_distribution_uses_core) {
        push @test_lib_dirs, File::Spec->rel2abs("$thread_distribution_root/lib", $old_dir);
    }
    if (@test_lib_dirs) {
        my $separator = $Config::Config{path_sep} || ':';
        my $test_lib_path = join $separator, @test_lib_dirs;
        $ENV{PERL5LIB} = defined($ENV{PERL5LIB}) && length($ENV{PERL5LIB})
            ? "$test_lib_path$separator$ENV{PERL5LIB}"
            : $test_lib_path;
    }

    # A few subprocess- or CPU-heavy tests routinely use most of the default
    # deadline and can cross it when the full parallel corpus contends for CPU.
    # Give those known outliers a stable minimum wall-clock allowance while
    # preserving any larger timeout requested by the caller.
    my $test_timeout = timeout_for_runner_test($test_file, $timeout);

    # These tests have their own watchdogs and scale them through this upstream
    # variable. Keep a caller's larger value, but do not let an internal
    # deadline expire before the resource-aware runner's outer deadline.
    local $ENV{PERL_TEST_TIMEOUT_FACTOR} = $ENV{PERL_TEST_TIMEOUT_FACTOR};
    my $minimum_watchdog_factor =
        $test_file =~ m{(?:^|/)perl5_t/t/re/pat_advanced(?:_thr)?\.t$}
            ? 6
            : $test_file =~ m{
                  (?:^|/)perl5_t/t/op/gv\.t$
                | (?:^|/)perl5_t/t/re/speed(?:_thr)?\.t$
              }x
                ? 2
                : undef;
    if (defined($minimum_watchdog_factor)
            && (!defined($ENV{PERL_TEST_TIMEOUT_FACTOR})
                || $ENV{PERL_TEST_TIMEOUT_FACTOR} < $minimum_watchdog_factor)) {
        $ENV{PERL_TEST_TIMEOUT_FACTOR} = $minimum_watchdog_factor;
    }

    local $ENV{JPERL_OPTS} = $test_file =~ m{
          re/pat.t
        | op/repeat.t
        | op/list.t
        | op/recurse.t
        | op/cond.t }x
        ? "-Xss256m" : "";

    # Skip memory-intensive tests (e.g., Long Monsters in re/pat.t with 300KB strings)
    # These tests can crash the JVM with StackOverflowError during regex backtracking
    local $ENV{PERL_SKIP_BIG_MEM_TESTS} = 1;

    # For perl5_t tests (especially Pod tests), change to the test directory
    # so they can find their test data files with relative paths
    my $local_test_dir = $test_dir;
    if ($thread_distribution_root) {
        $local_test_dir = $thread_distribution_root;
    }
    elsif ($test_file =~ m{^perl5_t/t/}) {
        # For core Perl 5 tests in perl5_t/t/, chdir to perl5_t/t
        # so they can find TestInit.pm via require
        $local_test_dir = 'perl5_t/t';
    }
    elsif ($test_file =~ m{^perl5_t/}) {
        my $distribution_root = module_distribution_root($test_file, $old_dir);
        if ($distribution_root) {
            $local_test_dir = $distribution_root;
        }
        else {
            # For module tests in perl5_t subdirectories
            # e.g., perl5_t/Pod/podlators/t/man/snippets.t -> perl5_t/Pod/podlators
            if ($test_file =~ m{^(.*)/t/[^/]+/[^/]+$}) {
                $local_test_dir = $1;
            }
            # For simple module tests like perl5_t/Text-Tabs/t/undef.t -> perl5_t/Text-Tabs
            # (tests with require './t/lib/ok.pl' expect to run from module directory)
            elsif ($test_file =~ m{^(perl5_t/[^/]+)/t/[^/]+$}) {
                $local_test_dir = $1;
            }
            else {
                # Otherwise, extract directory from test file path
                $local_test_dir = $test_file;
                $local_test_dir =~ s{/[^/]+$}{};
            }
        }
    }
    # For tests in t/ directory (t/op/, t/base/, etc.), change to t/
    # so they can find ./test.pl via require
    # But not for ExifTool tests which need to run from their root dir
    elsif ($test_file =~ m{^t/} && !-f 't/TestLib.pm') {
        $local_test_dir = 't';
    }
    # For tests in perl5_t/t/ directory, change to perl5_t/t/
    # so they can find ./test.pl via require
    elsif ($test_file =~ m{^perl5_t/t/}) {
        $local_test_dir = 'perl5_t/t';
    }
    # For CPAN module tests with absolute paths (e.g., /path/to/Module-1.23/t/test.t)
    # chdir to the module root so require "./t/util.pl" works
    elsif ($test_file =~ m{^(/.*)/t/[^/]+\.t$}) {
        $local_test_dir = $1;
    }

    # These tests execute programs through literal ./perl paths. Run them in a
    # private overlay so concurrent runner processes cannot share either the
    # launcher or generated programs. All authoritative test-tree entries
    # remain read-only links; only perl and progtmp* live in the private cwd.
    my $private_test_root;
    my $private_test_dir;
    my $test_name;
    my $test_launcher = $abs_jperl;
    if ($^O ne 'MSWin32' && $^O ne 'cygwin' && $^O ne 'msys'
            && $test_file =~ m{(?:^|/)perl5_t/t/(?:japh/abigail|op/(?:magic|taint)|run/fresh_perl)\.t$}) {
        my $source_test_dir = File::Spec->rel2abs('perl5_t/t', $old_dir);
        my $source_lib_dir = File::Spec->rel2abs('perl5_t/lib', $old_dir);
        $private_test_root = tempdir('perlonjava-core-XXXXXX', TMPDIR => 1, CLEANUP => 1);
        $private_test_dir = File::Spec->catdir($private_test_root, 't');
        mkdir $private_test_dir or die "Cannot create private test cwd: $!";
        symlink $source_lib_dir, File::Spec->catfile($private_test_root, 'lib')
            or die "Cannot link private Perl library tree: $!";
        opendir my $source, $source_test_dir
            or die "Cannot read $source_test_dir: $!";
        while (defined(my $entry = readdir $source)) {
            next if $entry eq '.' || $entry eq '..' || $entry eq 'perl';
            next if $entry =~ /^progtmp/;
            symlink File::Spec->catfile($source_test_dir, $entry),
                    File::Spec->catfile($private_test_dir, $entry)
                or die "Cannot link private test-tree entry $entry: $!";
        }
        closedir $source;
        # The selected jperl is normally a shell script. Kernels do not
        # reliably allow a script to be the interpreter of another shebang
        # script, so use a native per-run trampoline which execs the exact
        # selected absolute launcher and forwards the generated script path.
        my $launcher_source = File::Spec->catfile($private_test_dir, '.jperl-launcher.c');
        my $launcher_binary = File::Spec->catfile($private_test_dir, 'perl');
        open my $launcher, '>', $launcher_source
            or die "Cannot create private launcher source: $!";
        print {$launcher} <<'NATIVE_LAUNCHER';
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
int main(int argc, char **argv) {
    const char *target = getenv("PERLONJAVA_SHEBANG_TARGET");
    if (target == NULL || *target == '\0') {
        fputs("PERLONJAVA_SHEBANG_TARGET is not set\n", stderr);
        return 127;
    }
    argv[0] = (char *)"./perl";
    execv(target, argv);
    perror("execv selected jperl");
    return 127;
}
NATIVE_LAUNCHER
        close $launcher or die "Cannot close private launcher source: $!";
        my @compiler = shellwords($Config::Config{cc} || 'cc');
        system(@compiler, $launcher_source, '-o', $launcher_binary) == 0
            or die "Cannot build private native jperl trampoline\n";
        unlink $launcher_source;
        # Invoke the native shim directly when available so it can preserve
        # the trampoline's argv[0] (./perl) as $^X. The shell launcher alone
        # replaces that identity before the JVM starts.
        my $native_shebang = File::Spec->catfile($old_dir, 'target', 'jperl-exec');
        if (-x $native_shebang) {
            $ENV{PERLONJAVA_EXECUTABLE} = $abs_jperl;
            $ENV{PERLONJAVA_SHEBANG_TARGET} = $native_shebang;
        } else {
            $ENV{PERLONJAVA_SHEBANG_TARGET} = $abs_jperl;
        }
        $local_test_dir = $private_test_dir;
        $test_name = $test_file =~ m{/op/magic\.t$} ? 'op/magic.t'
                   : $test_file =~ m{/op/taint\.t$} ? 'op/taint.t'
                   : $test_file =~ m{/run/fresh_perl\.t$} ? 'run/fresh_perl.t'
                   : 'japh/abigail.t';
        # Run through the private ./perl name so Perl's $^X matches the
        # interpreter path expected by shebang-sensitive core tests.
        $test_launcher = './perl';
    }

    my $test_runner_cwd = $local_test_dir && -d $local_test_dir
        ? File::Spec->rel2abs($local_test_dir, $old_dir)
        : $old_dir;
    chdir($local_test_dir) if $local_test_dir && -d $local_test_dir;
    # Project-owned unit tests may chdir and launch nested Perl processes.
    # Give those tests an absolute $0 so nested invocations still resolve the
    # selected script after the working directory changes. Keep the existing
    # relative-path behavior for upstream suites that rely on Perl's $0 rules.
    if (!defined $test_name) {
        if ($test_file =~ m{(?:^|/)src/test/resources/unit/}
                && !File::Spec->file_name_is_absolute($test_file)) {
            $test_name = File::Spec->rel2abs($test_file, $old_dir);
        } else {
            $test_name = File::Spec->file_name_is_absolute($test_file)
                ? $test_file
                : File::Spec->abs2rel(
                    File::Spec->rel2abs($test_file, $old_dir), $test_runner_cwd);
        }
    }

    # stat.t checks -t and opens /dev/tty. The isolated runner session has no
    # controlling terminal, so run this test under script's pseudo-terminal.
    my @test_command = ($test_launcher, $test_name);
    if ($test_file =~ m{(?:^|/)perl5_t/t/op/stat\.t$}
            && $^O ne 'MSWin32' && $^O ne 'cygwin' && $^O ne 'msys') {
        my ($script) = grep { -x $_ }
            map { File::Spec->catfile($_, 'script') } File::Spec->path;
        if (defined $script) {
            if ($^O eq 'darwin' || $^O eq 'freebsd'
                    || $^O eq 'openbsd' || $^O eq 'netbsd') {
                @test_command = ($script, '-q', File::Spec->devnull(), $abs_jperl, $test_name);
            } else {
                my $command = join ' ', map { shell_quote($_) } ($abs_jperl, $test_name);
                @test_command = ($script, '-q', '-c', $command, File::Spec->devnull());
            }
        }
    }

    # Try to use system timeout command if available.
    # Use --kill-after (-k) so a SIGTERM that the JVM ignores is followed
    # by SIGKILL after a grace period; otherwise wedged jperl processes
    # outlive the timeout. GNU coreutils `timeout` (Linux, macOS via
    # homebrew/gtimeout) supports -k. Windows ships a `timeout.exe` that is
    # NOT GNU timeout (it's a sleep-with-countdown), so we skip detection
    # there and fall back to the alarm-based path.
    my $timeout_program = '';
    my $is_windows = ($^O eq 'MSWin32' || $^O eq 'cygwin' || $^O eq 'msys');
    my $kill_after = 10;  # seconds between SIGTERM and SIGKILL
    if (!$is_windows) {
        if (system('which timeout >/dev/null 2>&1') == 0) {
            $timeout_program = 'timeout';
        } elsif (system('which gtimeout >/dev/null 2>&1') == 0) {
            # macOS with coreutils
            $timeout_program = 'gtimeout';
        }
    }

    # Never inherit an interactive terminal as stdin: a test that reads from
    # it would receive SIGTTIN and stop indefinitely as a background group.
    my $devnull = File::Spec->devnull();

    # Capture output with timeout
    my $output = '';
    my $exit_code = 0;
    my $raw_output_path = "/tmp/perl_test_output_$$" . "_" . time()
        . "_" . int(rand(1000)) . ".log";
    my $output_captured = 0;

    if ($timeout_program) {
        # Put the complete test tree in a runner-owned session. GNU timeout's
        # foreground mode keeps jperl and every nested fresh_perl process in
        # that group. If the direct JVM exits on timeout but a descendant does
        # not, the final group kill below still removes the orphan.
        my $launcher_pid = fork();
        die "Cannot fork test launcher: $!" unless defined $launcher_pid;
        if ($launcher_pid == 0) {
            my $session_id = setsid();
            defined $session_id or die "Cannot create test session: $!";
            open STDIN, '<', $devnull or die "Cannot open $devnull: $!";
            open STDOUT, '>', $raw_output_path
                or die "Cannot open $raw_output_path: $!";
            open STDERR, '>&', \*STDOUT or die "Cannot redirect stderr: $!";
            exec {
                $timeout_program
            } $timeout_program, '--foreground', '-k', "${kill_after}s",
                "${test_timeout}s", @test_command;
            die "Cannot execute $timeout_program: $!";
        }

        waitpid($launcher_pid, 0);
        my $wait_status = $?;
        if (WIFEXITED($wait_status)) {
            $exit_code = WEXITSTATUS($wait_status);
        } elsif (WIFSIGNALED($wait_status)) {
            $exit_code = 128 + WTERMSIG($wait_status);
        } else {
            $exit_code = 1;
        }

        # Negative PID targets the complete runner-owned session group. It is
        # safe when already empty, cleans up detached descendants after normal
        # completion, and catches children reparented after a timeout killed
        # their direct Java parent.
        kill 'KILL', -$launcher_pid;

        if (open my $fh, '<:raw', $raw_output_path) {
            local $/;
            $output = <$fh> // '';
            close $fh;
        }
        $output_captured = 1;
    } else {
        # Fallback to alarm-based timeout
        my $cmd = join(' ', map { shell_quote($_) } @test_command)
            . " < $devnull 2>&1";
        eval {
            local $SIG{ALRM} = sub { die "timeout\n" };
            alarm($test_timeout);
            $output = `$cmd`;
            $exit_code = $? >> 8;
            alarm(0);
        };
        if ($@ && $@ =~ /timeout/) {
            $exit_code = 124;  # Same as timeout command
        }
    }

    if (!$output_captured && open my $fh, '>', $raw_output_path) {
        print $fh $output;
        close $fh;
    }

    # Restore directory
    chdir($old_dir);
    remove_tree($private_test_root) if defined $private_test_root && -d $private_test_root;

    # Check if it was a timeout.
    # 124 = GNU timeout sent SIGTERM and child exited.
    # 137 = 128 + SIGKILL (9), child was hard-killed by `timeout -k`.
    # 143 = 128 + SIGTERM (15), child exited due to SIGTERM.
    if ($exit_code == 124 || $exit_code == 137 || $exit_code == 143) {
        return {
            status => 'timeout',
            ok_count => 0, not_ok_count => 0, total_tests => 0,
            planned_tests => 0, actual_tests_run => 0, incomplete_tests => 0,
            skip_count => 0, todo_count => 0,
            errors => ['Test timed out'], missing_features => []
            , raw_output_path => $raw_output_path
        };
    }

    my $result = parse_tap_output($output, $exit_code);
    $result->{raw_output_path} = $raw_output_path;
    # Preserve a bounded diagnostic tail in the JSON report and CI log.  Raw
    # output normally lives in /tmp on the worker and disappears before an
    # uploaded report can be inspected.
    $result->{failure_output} = substr($output, -32768)
        if $result->{status} ne 'pass';
    return $result;
}

sub requires_cpu_heavy_slot {
    my ($test_file) = @_;
    return $test_file =~ m{
          (?:^|/)perl5_t/t/re/pat_psycho(?:_thr)?\.t$
        | (?:^|/)perl5_t/t/re/speed(?:_thr)?\.t$
    }x;
}

sub start_test_job {
    my ($test_queue, $children, $total_files, $queue_index) = @_;

    return unless @$test_queue;

    $queue_index //= 0;
    my ($test) = splice @$test_queue, $queue_index, 1;
    my $test_file = $test->{test_file};
    my $test_index = $test->{test_index};

    my $pid = fork();
    if (!defined $pid) {
        die "Cannot fork: $!";
    } elsif ($pid == 0) {
        # Child process
        my $result = run_single_test($test_file);

        # Exactly one canonical path per child PID so the parent's waitpid reap
        # reads the matching JSON — never scan shared /tmp/perl_test_* blobs.
        my $result_path = "/tmp/perl_test_runner_result_$$";
        if (open my $fh, '>', $result_path) {
            print $fh JSON::PP->new->utf8->encode({
                test_file => $test_file,
                test_index => $test_index,
                result => $result
            });
            close $fh;
        }

        exit(0);
    } else {
        # Parent process
        $children->{$pid} = {
            test_file => $test_file,
            test_index => $test_index,
            start_time => time(),
            child_pid => $pid,
            scheduler_weight => $test->{scheduler_weight},
            resource_class => $test->{resource_class},
        };
    }
}

sub parse_tap_output {
    my ($output, $exit_code) = @_;

    # Handle undefined output
    $output = '' unless defined $output;

    my @lines = split /\n/, $output;
    my ($ok_count, $not_ok_count, $total_tests) = (0, 0, 0);
    my ($skip_count, $todo_count) = (0, 0);
    my (@errors, @missing_features);
    my $planned_tests = 0;  # From 1..N line
    my $actual_tests_run = 0;  # Actual ok + not ok count

    # Parse TAP output
    for my $line (@lines) {
        # Lexical re 'debugcolor' can leave an ANSI reset immediately before a
        # top-level TAP result. Remove terminal control sequences before
        # deciding whether the line is TAP or indented subtest output.
        $line =~ s/\e\[[0-?]*[ -\/]*[@-~]//g;

        # Skip indented subtest output.  A top-level format can itself emit
        # padding before a concatenated assertion ("   <ok 103 - ..."), so
        # retain that very specific continuation shape for the TAP scanner.
        my $format_tap_continuation =
                $line =~ /^\s*<(?:not ok|ok)\s+\d+\s+-/;
        next if $line =~ /^\s+/ && !$format_tap_continuation;
        
        $line =~ s/^\s+|\s+$//g;  # trim trailing whitespace
        next unless $line;

        # Test plan
        if ($line =~ /^1\.\.(\d+)/) {
            $planned_tests = $1;
            $total_tests = $1;
            # Some core tests deliberately emit the first assertion on the
            # same physical line as the plan (for example, a child script
            # assembled with print statements and no newlines).  Keep parsing
            # the remainder instead of discarding that assertion.
            $line =~ s/^1\.\.\d+//;
            next unless $line =~ /\S/;
        }

        # Test results (only count top-level tests, not subtest internals).
        # A format can deliberately write to the selected TAP handle without a
        # trailing newline.  It can therefore leave one or more complete TAP
        # assertions attached to format text or to each other (as in
        # comp/parser.t).  Parse every result-shaped assertion, rather than
        # only the one at the end of the physical line.  Some core tests
        # concatenate output from independent subprocesses, whose TAP plans
        # restart at 1; their repeated test numbers are distinct assertions.
        my $found_tap_result = 0;
        while ($line =~ /(not ok|ok)\s+(\d+)(?=\s|$|(?:ok|not ok)\b|<)/g) {
            my ($tap_prefix, $tap_number) = ($1, $2);
            $found_tap_result = 1;
            my $tap_suffix = substr($line, pos($line));
            if ($tap_prefix eq 'ok') {
                $ok_count++;
                $actual_tests_run++;
                $skip_count++ if $tap_suffix =~ /#\s*skip/i;
                $todo_count++ if $tap_suffix =~ /#\s*todo/i;
            } elsif ($tap_suffix =~ /#\s*TODO\b/i) {
                # "not ok ... # TODO" = expected failure, counts as OK in TAP
                $ok_count++;
                $actual_tests_run++;
                $todo_count++;
            } else {
                $not_ok_count++;
                $actual_tests_run++;
            }
        }
        # TAP also permits unnumbered assertions.  A few Perl core tests use
        # these deliberately (including assertions emitted during BEGIN/CHECK/
        # END), and some older tests concatenate the keyword directly with the
        # number ("ok12").  Count those forms too; otherwise a fully executed
        # test is incorrectly reported as incomplete.
        if (!$found_tap_result
                && $line =~ /^(not ok|ok)(?:\s+|$)/) {
            my $tap_prefix = $1;
            $found_tap_result = 1;
            if ($tap_prefix eq 'ok') {
                $ok_count++;
                $actual_tests_run++;
            } else {
                $not_ok_count++;
                $actual_tests_run++;
            }
        }
        if (!$found_tap_result
                && $line =~ /^(not ok|ok)(\d+)(?=\s|$)/) {
            my $tap_prefix = $1;
            $found_tap_result = 1;
            if ($tap_prefix eq 'ok') {
                $ok_count++;
                $actual_tests_run++;
            } else {
                $not_ok_count++;
                $actual_tests_run++;
            }
        }
        next if $found_tap_result;

        # Detect "Looks like you planned N tests but ran M" message
        if ($line =~ /looks like you planned (\d+) tests but ran (\d+)/i) {
            $planned_tests = $1 unless $planned_tests;
            $actual_tests_run = $2 unless $actual_tests_run;
        }

        # Look for errors and missing features
        my $line_lower = lc($line);
        if ($line_lower =~ /error|fatal|died|exception|abort|not implemented|unimplemented|unsupported|syntax error|compilation failed|can't locate|undefined subroutine|bareword not allowed/) {
            push @errors, $line;

            # Identify missing features
            for my $feature (keys %feature_patterns) {
                for my $pattern (@{$feature_patterns{$feature}}) {
                    if ($line_lower =~ /$pattern/) {
                        push @missing_features, $feature;
                        last;
                    }
                }
            }
        }
    }

    # Calculate actual tests run if not already set
    $actual_tests_run = $ok_count + $not_ok_count unless $actual_tests_run;

    # Calculate incomplete tests (tests that were blocked/never ran)
    my $incomplete_tests = 0;
    if ($planned_tests > 0 && $actual_tests_run < $planned_tests) {
        $incomplete_tests = $planned_tests - $actual_tests_run;
    }

    # If no test plan found, use count
    $total_tests = $ok_count + $not_ok_count if $total_tests == 0;

    # Add incomplete tests to not_ok_count for visibility in pass rate
    # These are tests that were planned but never ran due to crashes
    $not_ok_count += $incomplete_tests;
    $total_tests = $planned_tests if $planned_tests > $total_tests;

    # Determine status
    my $status;
    if ($incomplete_tests > 0) {
        # Incomplete run is a special high-priority case
        $status = 'incomplete';
    } elsif ($exit_code != 0 && $not_ok_count == 0) {
        # A complete all-ok TAP stream does not make a failed child process a
        # pass. Runtime cleanup and END blocks can fail after the final TAP line.
        $status = 'error';
    } elsif ($ok_count == 0 && $not_ok_count == 0) {
        $status = $exit_code == 0 ? 'pass' : 'error';
    } elsif ($not_ok_count == 0 && $ok_count > 0) {
        $status = 'pass';
    } elsif ($ok_count > 0) {
        $status = 'fail';
    } else {
        $status = 'error';
    }

    # Only track missing features if the test didn't pass
    # This prevents false positives from test descriptions/comments mentioning features
    if ($status ne 'pass') {
        # Remove duplicates
        my %seen;
        @missing_features = grep !$seen{$_}++, @missing_features;
    } else {
        # Test passed - clear any false positive feature detections
        @missing_features = ();
    }

    return {
        status => $status,
        ok_count => $ok_count,
        not_ok_count => $not_ok_count,
        total_tests => $total_tests,
        planned_tests => $planned_tests,
        actual_tests_run => $actual_tests_run,
        incomplete_tests => $incomplete_tests,
        skip_count => $skip_count,
        todo_count => $todo_count,
        errors => \@errors,
        missing_features => \@missing_features,
        exit_code => $exit_code,
    };
}

sub print_summary {
    print "\nTEST SUMMARY:\n";
    printf "  Total files: %d\n", $summary{pass} + $summary{fail} + $summary{error} + $summary{timeout} + $summary{incomplete};
    printf "  Passed:      %d\n", $summary{pass};
    printf "  Failed:      %d\n", $summary{fail};
    printf "  Errors:      %d\n", $summary{error};
    printf "  Timeouts:    %d\n", $summary{timeout};
    printf "  Incomplete:  %d\n", $summary{incomplete};
    print "\n";
    printf "  Total tests: %d\n", $summary{total_tests};
    printf "  OK:          %d\n", $summary{total_ok};
    printf "  Not OK:      %d\n", $summary{total_not_ok};
    printf "  Skipped:     %d\n", $summary{total_skipped} if $summary{total_skipped};
    printf "  TODO:        %d\n", $summary{total_todo} if $summary{total_todo};

    if ($summary{total_tests} > 0) {
        my $pass_rate = ($summary{total_ok} / $summary{total_tests}) * 100;
        printf "  Pass rate:   %.1f%%\n", $pass_rate;
    }
    
    print_aborted_tests();
    # Show incomplete test opportunities
    print_incomplete_opportunities();
    print_complete_failure_opportunities();
}

sub print_aborted_tests {
    # An error with no TAP results means the test aborted before it could emit
    # a plan or any assertions. Keep this separate from intentionally empty
    # or skip-only tests, which complete successfully.
    my @aborted_tests;
    for my $file (keys %results) {
        my $result = $results{$file};
        next unless $result->{status} eq 'error'
            && ($result->{actual_tests_run} || 0) == 0;

        push @aborted_tests, {
            file => $file,
            error => $result->{errors},
            exit_code => $result->{exit_code},
        };
    }

    return unless @aborted_tests;

    @aborted_tests = sort { $a->{file} cmp $b->{file} } @aborted_tests;

    print "\n🛑 ABORTED TESTS (no TAP assertions emitted):\n";
    print "(Tests that exited with an error before producing a TAP plan or result)\n\n";
    printf "  Total aborted tests: %d files\n\n", scalar(@aborted_tests);

    for my $test (@aborted_tests) {
        printf "  %-40s  exit %s\n",
               $test->{file},
               defined $test->{exit_code} ? $test->{exit_code} : '?';
        if ($test->{error} && @{$test->{error}} > 0) {
            my $error = $test->{error}[0];
            $error = substr($error, 0, 120) . "..." if length($error) > 120;
            print "      Error: $error\n";
        }
    }
}

sub print_incomplete_opportunities {
    # Find all incomplete tests and sort by blocked test count
    my @incomplete_tests;
    for my $file (keys %results) {
        my $result = $results{$file};
        if ($result->{status} eq 'incomplete' && $result->{incomplete_tests} > 0) {
            push @incomplete_tests, {
                file => $file,
                incomplete => $result->{incomplete_tests},
                planned => $result->{planned_tests},
                actual => $result->{actual_tests_run},
                errors => $result->{errors},
            };
        }
    }
    
    return unless @incomplete_tests;
    
    # Sort by blocked test count (descending)
    @incomplete_tests = sort { $b->{incomplete} <=> $a->{incomplete} } @incomplete_tests;
    
    print "\n🎯 HIGH-PRIORITY OPPORTUNITIES (Incomplete Test Runs):\n";
    print "(Tests that crashed/failed before completion - fixing these unlocks many tests at once)\n\n";
    
    my $total_blocked = 0;
    for my $test (@incomplete_tests) {
        $total_blocked += $test->{incomplete};
    }
    
    printf "  Total incomplete tests: %d files, %d blocked tests\n\n", scalar(@incomplete_tests), $total_blocked;
    
    # Show top 10 or all if fewer
    my $show_count = @incomplete_tests > 10 ? 10 : scalar(@incomplete_tests);
    print "  Top $show_count incomplete test files (by blocked test count):\n\n";
    
    for my $i (0 .. $show_count - 1) {
        my $test = $incomplete_tests[$i];
        printf "  %2d. %-40s  Blocked: %4d tests (%d/%d ran)\n",
               $i + 1,
               $test->{file},
               $test->{incomplete},
               $test->{actual},
               $test->{planned};
        
        # Show first error if available
        if ($test->{errors} && @{$test->{errors}} > 0) {
            my $error = $test->{errors}[0];
            # Truncate long errors
            $error = substr($error, 0, 80) . "..." if length($error) > 80;
            print "      Error: $error\n";
        }
    }
}

sub print_complete_failure_opportunities {
    # Completed TAP runs can still contain many explicit failed assertions.
    # Keep these separate from incomplete runs, whose counts also include
    # planned assertions that never ran.
    my @failed_tests;
    for my $file (keys %results) {
        my $result = $results{$file};
        next unless $result->{status} eq 'fail' && $result->{not_ok_count} > 0;

        push @failed_tests, {
            file => $file,
            failed => $result->{not_ok_count},
            ok => $result->{ok_count},
            total => $result->{total_tests},
            errors => $result->{errors},
        };
    }

    return unless @failed_tests;

    @failed_tests = sort { $b->{failed} <=> $a->{failed} } @failed_tests;

    my $total_failed = 0;
    $total_failed += $_->{failed} for @failed_tests;

    print "\n📈 COMPLETE TEST RUNS (Failed Assertions):\n";
    print "(Tests that completed their TAP plan but reported explicit failures)\n\n";
    printf "  Total complete-run failures: %d assertions across %d files\n\n",
           $total_failed, scalar(@failed_tests);

    my $show_count = @failed_tests > 10 ? 10 : scalar(@failed_tests);
    print "  Top $show_count complete test files (by failed assertion count):\n\n";

    for my $i (0 .. $show_count - 1) {
        my $test = $failed_tests[$i];
        printf "  %2d. %-40s  Failed: %4d assertions (%d/%d ok)\n",
               $i + 1,
               $test->{file},
               $test->{failed},
               $test->{ok},
               $test->{total};
        if ($test->{errors} && @{$test->{errors}} > 0) {
            my $error = $test->{errors}[0];
            $error = substr($error, 0, 80) . "..." if length($error) > 80;
            print "      Error: $error\n";
        }
    }
}

sub print_feature_impact {
    return unless %feature_impact;

    print "\nFEATURE IMPACT ANALYSIS:\n";
    print "(Features that, if implemented, would likely improve the most tests)\n\n";

    # Sort features by impact
    my @sorted_features = sort { @{$feature_impact{$b}} <=> @{$feature_impact{$a}} }
                          keys %feature_impact;

    for my $i (0 .. 9) {  # Top 10
        last if $i >= @sorted_features;
        my $feature = $sorted_features[$i];
        my $count = @{$feature_impact{$feature}};
        printf "  %-15s - affects %3d test files\n", $feature, $count;
    }

    print "\nTop 3 features to prioritize:\n";
    for my $i (0 .. 2) {
        last if $i >= @sorted_features;
        my $feature = $sorted_features[$i];
        my $count = @{$feature_impact{$feature}};
        printf "  %d. %s: %d test files would benefit\n", $i + 1, $feature, $count;
    }
}

sub save_results {
    my ($filename) = @_;

    my $report = {
        timestamp => scalar(localtime),
        jperl_path => $jperl_path,
        summary => \%summary,
        feature_impact => \%feature_impact,
        results => \%results,
    };

    open my $fh, '>', $filename or die "Cannot write to $filename: $!\n";
    # Reports are byte streams. Without utf8(), an unflagged diagnostic byte
    # (for example from a raw regex fixture) is written verbatim and can make
    # the nominal JSON file invalid UTF-8. Preserve raw test output separately,
    # but always emit standards-compliant UTF-8 JSON for CI/report consumers.
    print $fh JSON::PP->new->utf8->pretty->encode($report);
    close $fh;

    print "\nDetailed results saved to: $filename\n";
}

sub print_usage {
    print <<"EOF";
Usage: $0 [OPTIONS] TEST_DIRECTORY [TEST_DIRECTORY2 ...]

Run Perl tests against PerlOnJava

Options:
  --jperl PATH     Path to jperl executable (default: ./jperl)
  --timeout SEC    Base timeout per test in seconds (default: 300; selected
                   subprocess-heavy tests have a documented minimum)
  --jobs|-j NUM    Total scheduling-unit budget (default: 5)
  --cpu-heavy-jobs NUM
                   Limit CPU-heavy fixtures without creating an exclusive
                   phase (optional, compatibility mode)
  --output FILE    Save detailed results to JSON file
  --strict-exit    Exit nonzero if any file fails, errors, times out, or is incomplete
  --help           Show this help message

Examples:
  $0 ../perl5/t
  $0 --jperl ./jperl --timeout 5 --jobs 8 ../perl5/t
  $0 -j 2 --output results.json ../perl5/t
  $0 perl5_t/Benchmark perl5_t/Pod
EOF
}
