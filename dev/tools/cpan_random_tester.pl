#!/usr/bin/env perl
#
# cpan_random_tester.pl - Random CPAN Module Tester for PerlOnJava
#
# Picks random modules from the CPAN index, installs them with jcpan
# (which also installs and tests dependencies), and maintains a
# persistent Markdown report of pass/fail results.
#
# Key features:
#   - Every module tested during a run (including dependencies) is
#     recorded separately, so each run yields many data points.
#   - Results are updated on re-test: if a dep that previously failed
#     now passes (because its own deps got installed), the record moves
#     from FAIL → PASS.
#   - PASS results record the git commit hash so that PASS→FAIL
#     regressions can be bisected.
#
# Usage:
#   perl dev/tools/cpan_random_tester.pl                   # Test 10 random modules
#   perl dev/tools/cpan_random_tester.pl --count 50        # Rolling window of 50 results
#   perl dev/tools/cpan_random_tester.pl --modules Foo::Bar,Baz::Qux  # Test specific modules
#   perl dev/tools/cpan_random_tester.pl --modules list.txt # Test modules from file
#   perl dev/tools/cpan_random_tester.pl --report-only      # Regenerate .md from .dat
#   perl dev/tools/cpan_random_tester.pl --timeout 120      # 2 min soft timeout
#   perl dev/tools/cpan_random_tester.pl --max-runtime 0    # disable 90 min hard cap
#   perl dev/tools/cpan_random_tester.pl --jobs 8           # Parallelize CPAN test files
#   perl dev/tools/cpan_random_tester.pl --install           # Install mode (deps stay)
#
# Output:
#   - dev/cpan-reports/cpan-compatibility.md        (human-readable report)
#   - dev/cpan-reports/cpan-compatibility-pass.dat  (machine-readable pass list)
#   - dev/cpan-reports/cpan-compatibility-fail.dat  (machine-readable fail list)
#   - dev/cpan-reports/cpan-compatibility-skip.dat  (machine-readable skip list)
#   - dev/cpan-reports/cpan-compatibility-perl-timeout.dat (standard Perl timed out)
#   - Per-module logs and diagnostic indexes to /tmp/cpan_random_logs/<Run-ID>/
#
# Run with `perl` (not jperl) because this script uses fork.
#
# Prerequisites:
#   - Build PerlOnJava first: make dev
#   - CPAN index must exist: ~/.cpan/sources/modules/02packages.details.txt.gz
#     (run `./jcpan` once interactively if missing)

use strict;
use warnings;
$| = 1;  # autoflush STDOUT so progress is visible when redirected to a file
use File::Basename;
use File::Copy qw(copy);
use File::Spec;
use File::Path qw(make_path);
use File::Temp qw(tempdir);
use Config;
use Fcntl qw(:flock);
use Getopt::Long;
use IO::Select;
use POSIX qw(strftime WNOHANG);
use Time::Local qw(timelocal);

# ──────────────────────────────────────────────────────────────────────
# Paths
# ──────────────────────────────────────────────────────────────────────
my $script_dir   = dirname(File::Spec->rel2abs($0));
my $project_root = File::Spec->catdir($script_dir, '..', '..');
my $jcpan        = File::Spec->catfile($project_root, 'jcpan');
my $report_dir   = File::Spec->catdir($project_root, 'dev', 'cpan-reports');
my $report_md    = File::Spec->catfile($report_dir, 'cpan-compatibility.md');
my $pass_dat     = File::Spec->catfile($report_dir, 'cpan-compatibility-pass.dat');
my $fail_dat     = File::Spec->catfile($report_dir, 'cpan-compatibility-fail.dat');
my $skip_dat     = File::Spec->catfile($report_dir, 'cpan-compatibility-skip.dat');
my $perl_fail_dat = File::Spec->catfile($report_dir, 'cpan-compatibility-perl-fail.dat');
my $perl_timeout_dat = File::Spec->catfile($report_dir, 'cpan-compatibility-perl-timeout.dat');
my $report_lock  = File::Spec->catfile(File::Spec->tmpdir, report_lock_name($project_root));
my $log_root     = '/tmp/cpan_random_logs';
my $run_id       = strftime('%Y%m%d-%H%M%S', localtime) . "-$$";
my $log_dir      = File::Spec->catdir($log_root, $run_id);
my $target_log_dir = File::Spec->catdir($log_dir, 'targets');
my $failure_log_dir = File::Spec->catdir($log_dir, 'failures');
my $regression_log_dir = File::Spec->catdir($log_dir, 'regressions');
my $perl_oracle_log_dir = File::Spec->catdir($log_dir, 'perl-oracle');
my $KILL_AFTER          = 10;   # seconds between SIGTERM and SIGKILL (used by run_with_timeout)
my $DEFAULT_MAX_RUNTIME = 10800; # 3 hours — hard cap per target (install or test)
my $MAX_CAPTURE_BYTES   = 1_000_000; # keep only this much child output in memory
my $interrupt_count    = 0;

# Child commands run in their own process groups, so the terminal's Ctrl-C
# reaches this supervisor but not the command being monitored. Defer cleanup
# to run_with_timeout's main loop, where the complete process tree is known.
$SIG{INT} = sub { $interrupt_count++ };

# jcpan -t soft timeouts (seconds): distribution root module -> timeout.
# Overrides --timeout for that target (heavy test suites).  The effective hard
# cap is extended when necessary so every exception gets its full soft timeout
# plus the configured idle grace period.
my %MODULE_TIMEOUT_SECONDS = (
    'Catalyst'           => 7200,
    'DBIx::Class'        => 9000,
    # Dancer2 was still producing passing test output when the 5400s hard cap
    # stopped the 2026-12-17 CPAN acceptance run.
    'Dancer2'            => 7200,
    # Template-Toolkit has a large test suite; the 300s run cap stopped it
    # while tests were still passing (at t/leak.t in the 2026-10-27 run).
    'Template::Toolkit'  => 1200,
    # t/01-Kamelon.t enumerates 291 syntaxes and takes 136s on the JVM / 182s
    # in the interpreter. The complete distribution suite also runs 225
    # benchmark parses; it passed in 3481s on the JVM.
    'Syntax::Kamelon'    => 4800,
    # Holiday::US builds a combined recurrence set before emitting assertions;
    # the focused test takes about 318s on the JVM.
    'DateTime::Event::Holiday::US' => 420,
    # DateTime::Set 0.3900's 23-test suite takes about 330s on the JVM.
    'DateTime::Set'      => 420,
    'Excel::Writer::XLSX' => 10800,
    'Image::ExifTool'    => 3600,
    # local::lib's shell.t launches PerlOnJava repeatedly while testing
    # activation under PATH=/; it passes, but exceeds the normal no-output
    # window because each nested launcher starts a JVM.
    'local::lib'         => 300,
);

# CPAN package index
my $packages_gz  = glob('~/.cpan/sources/modules/02packages.details.txt.gz');

# ──────────────────────────────────────────────────────────────────────
# CLI options
# ──────────────────────────────────────────────────────────────────────
my $count       = 10;
my $count_option_supplied = 0;
my $timeout        = 2400;  # soft wall-clock timeout; progress can extend it
my $activity_grace = 600;   # after soft timeout, allow this many idle seconds
my $max_runtime    = $DEFAULT_MAX_RUNTIME;  # hard cap per target module
my $progress_interval = 60;
my $jcpan_jobs  = 1;      # passed through as `jcpan --jobs N`
my $process_snapshots = 0;
my $report_only = 0;
my $install     = 0;      # --install: use jcpan (install) instead of jcpan -t
my $retest_age  = 0;      # --retest-age DAYS: include modules tested N+ days ago
my $modules_arg = '';     # --modules: comma-separated list or file path
my $help        = 0;
my $seed;
my $perl_oracle = 'failures'; # failures (default) or never
my $perl_oracle_timeout = 600;
my $strict_exit = 0;          # fail if an explicitly selected target is not PASS

GetOptions(
    'count|n=i'    => sub {
        $count = $_[1];
        $count_option_supplied = 1;
    },
    'timeout=i'    => \$timeout,
    'activity-grace=i' => \$activity_grace,
    'max-runtime=i' => \$max_runtime,
    'progress-interval=i' => \$progress_interval,
    'jobs=i'       => \$jcpan_jobs,
    'process-snapshots' => \$process_snapshots,
    'report-only'  => \$report_only,
    'install'      => \$install,
    'retest-age=i' => \$retest_age,
    'modules=s'    => \$modules_arg,
    'seed=i'       => \$seed,
    'perl-oracle=s' => \$perl_oracle,
    'perl-oracle-timeout=i' => \$perl_oracle_timeout,
    'strict-exit'   => \$strict_exit,
    'help|h'       => \$help,
) or die "Error in command line arguments\n";

if ($help) {
    print_usage();
    exit 0;
}

die "--timeout must be a positive integer\n" unless $timeout > 0;
die "--activity-grace must be a positive integer\n" unless $activity_grace > 0;
die "--max-runtime must be 0 or a positive integer\n" unless $max_runtime >= 0;
die "--progress-interval must be 0 or a positive integer\n" unless $progress_interval >= 0;
die "--jobs must be a positive integer\n" unless $jcpan_jobs > 0;
die "--perl-oracle must be 'failures' or 'never'\n"
    unless $perl_oracle eq 'failures' || $perl_oracle eq 'never';
die "--perl-oracle-timeout must be a positive integer\n"
    unless $perl_oracle_timeout > 0;

# An explicit target count without --retest-age runs a rolling random sample.
# The no-option default remains untested modules plus previous failures.
my $sliding_window = $count_option_supplied && $retest_age <= 0 && !$modules_arg;

sub effective_timeout_limits {
    my ($module, $default_soft, $idle_grace, $hard_cap, $overrides) = @_;
    my $has_override = exists $overrides->{$module};
    my $soft_limit = $has_override ? $overrides->{$module} : $default_soft;
    my $effective_hard_cap = $hard_cap;

    if ($has_override && $effective_hard_cap) {
        my $minimum_hard_cap = $soft_limit + $idle_grace;
        $effective_hard_cap = $minimum_hard_cap
            if $effective_hard_cap < $minimum_hard_cap;
    }

    return ($soft_limit, $effective_hard_cap);
}

# The oracle is a follow-up phase for one selected target, not a fresh target
# with an independent budget. Keep its own configured cap for normal runs,
# but never let it exceed the selected target's effective --max-runtime.
sub effective_oracle_timeout_limits {
    my ($oracle_timeout, $target_hard_cap) = @_;
    my $hard_cap = $oracle_timeout;
    $hard_cap = $target_hard_cap
        if $target_hard_cap && $target_hard_cap < $hard_cap;
    return ($hard_cap, $hard_cap);
}

# ──────────────────────────────────────────────────────────────────────
# Setup
# ──────────────────────────────────────────────────────────────────────
make_path($report_dir) unless -d $report_dir;

srand($seed) if defined $seed;

# Get current git commit hash (recorded with PASS results for bisecting)
my $git_commit = `git -C '$project_root' rev-parse --short HEAD 2>/dev/null`;
chomp $git_commit;
$git_commit ||= 'unknown';

# Load existing results
my (%pass_modules, %fail_modules, %skip_modules, %perl_fail_modules, %perl_timeout_modules);
with_report_lock(sub {
    reload_report_state();
    if ($count_option_supplied) {
        my $removed = trim_report_state($count);
        if ($removed) {
            save_report_state();
            print "Removed $removed oldest report entries at startup; Modules Tested is capped at $count.\n";
        }
    }
});

if ($report_only) {
    with_report_lock(sub {
        reload_report_state();
        generate_report();
    });
    print "Report updated: $report_md\n";
    exit 0;
}

# ──────────────────────────────────────────────────────────────────────
# Load CPAN index and extract distribution-level module names
# ──────────────────────────────────────────────────────────────────────
print "Loading CPAN package index...\n";
die "CPAN index not found at $packages_gz\nRun ./jcpan once to download it.\n"
    unless -f $packages_gz;

my %dist_to_module;
my %dist_to_canonical_module;
my %module_to_dist;

open my $gz, '-|', "gzcat '$packages_gz'" or die "Cannot read $packages_gz: $!\n";
while (<$gz>) {
    next if /^\s*$/ || /^[A-Za-z-]+:\s/ || /^\s/;  # skip header
    chomp;
    my ($module, $version, $dist) = split /\s+/, $_, 3;
    next unless $module && $dist;

    my ($archive) = $dist =~ m{([^/]+)\.(?:tar\.gz|tgz)$};
    next unless $archive;

    next if $module =~ /^[a-z]/;          # pragmas
    next if $module =~ /^perl$/i;
    next if $module =~ /^Acme::/;         # joke modules
    next if $module =~ /^Bundle::/;
    next if $module =~ /^Task::/;

    $module_to_dist{$module} = $dist;
    $dist_to_module{$dist} //= $module;
    # The package index is authoritative. Deriving a module name from the
    # archive fails for distributions whose version is separated by a dot
    # instead of a hyphen (for example EasyDB.0.5b2.tgz).
    $dist_to_canonical_module{$archive} //= $dist_to_module{$dist};
}
close $gz;

my @all_modules = sort values %dist_to_module;
printf "Loaded %d unique distributions (%d total packages)\n",
    scalar @all_modules, scalar keys %module_to_dist;

# Remove already-tested modules (only PASS — re-test FAILs in case deps are now available)
# If --retest-age is set, re-test existing report entries tested N+ days ago.
my @candidates;

if ($modules_arg) {
    # User provided specific module list
    @candidates = parse_module_list($modules_arg);
    printf "Testing %d user-specified modules\n", scalar @candidates;
} elsif ($retest_age > 0) {
    # Restrict to modules last tested N+ days ago (for concurrent instance work).
    # Use the report records directly instead of @all_modules: the report also
    # contains dependency modules, not just the distribution-root modules chosen
    # from the CPAN index.
    my $cutoff_date = cutoff_date_for_days_ago($retest_age);
    # Historical reports may contain an archive basename instead of the
    # module name (for example EasyDB.0.5b2). Resolve those names using the
    # current package index before selecting a retest, and migrate the saved
    # result key so a later failure is compared with the previous PASS.
    for my $records (\%pass_modules, \%fail_modules, \%skip_modules, \%perl_fail_modules, \%perl_timeout_modules) {
        normalize_report_module_aliases($records, \%module_to_dist, \%dist_to_canonical_module);
    }
    my %seen;
    for my $mod (sort (keys %pass_modules, keys %fail_modules, keys %perl_fail_modules, keys %perl_timeout_modules)) {
        next if $seen{$mod}++;
        next if $skip_modules{$mod};

        my $record;
        if ($pass_modules{$mod}) {
            $record = $pass_modules{$mod};
        } elsif ($fail_modules{$mod}) {
            $record = $fail_modules{$mod};
        } elsif ($perl_fail_modules{$mod}) {
            $record = $perl_fail_modules{$mod};
        } elsif ($perl_timeout_modules{$mod}) {
            $record = $perl_timeout_modules{$mod};
        } else {
            next;  # Skip untested
        }

        my $test_date = $record->{date} // '';
        push @candidates, $mod if !$test_date || $test_date le $cutoff_date;
    }
    printf "Candidates at least %d days old: %d\n", $retest_age, scalar @candidates;
} elsif ($sliding_window) {
    # Sample both new and previously tested distributions from the full index.
    @candidates = @all_modules;
    printf "Candidates in sliding window: %d\n", scalar @candidates;
} else {
    # Default: untested + failures (in case their deps got installed)
    for my $mod (@all_modules) {
        next if $pass_modules{$mod};
        next if $skip_modules{$mod};
        push @candidates, $mod;
    }
    printf "Candidates (not yet passing): %d\n", scalar @candidates;
}

# Shuffle candidates to ensure randomization (they may be in alphabetical order from @all_modules)
for my $i (0 .. scalar(@candidates) - 1) {
    my $j = $i + int(rand(scalar(@candidates) - $i));
    @candidates[$i, $j] = @candidates[$j, $i];
}

if (!@candidates) {
    print "All modules have been tested! Use --report-only to regenerate the report.\n";
    finalize_report_state();
    exit 0;
}

# ──────────────────────────────────────────────────────────────────────
# Randomly select modules to test
# ──────────────────────────────────────────────────────────────────────
my @selected;
if ($modules_arg) {
    # Already selected by user
    @selected = @candidates;
} elsif ($count >= scalar @candidates) {
    @selected = @candidates;
} else {
    my @pool = @candidates;
    for my $i (0 .. $count - 1) {
        my $j = $i + int(rand(scalar(@pool) - $i));
        @pool[$i, $j] = @pool[$j, $i];
    }
    @selected = @pool[0 .. $count - 1];
}

for my $dir ($target_log_dir, $failure_log_dir, $regression_log_dir, $perl_oracle_log_dir) {
    make_path($dir) unless -d $dir;
}

printf "\nTesting %d randomly selected modules (soft timeout: %ds, activity grace: %ds, max runtime: %ds, jcpan jobs: %d, commit: %s):\n",
    scalar @selected, $timeout, $activity_grace, $max_runtime, $jcpan_jobs, $git_commit;
if (%MODULE_TIMEOUT_SECONDS) {
    print "Per-module soft timeouts: ",
        join(', ', map { "$_=${MODULE_TIMEOUT_SECONDS{$_}}s" } sort keys %MODULE_TIMEOUT_SECONDS),
        "\n";
}
print "=" x 70, "\n\n";

# ──────────────────────────────────────────────────────────────────────
# Test each module and harvest results for all deps too
# ──────────────────────────────────────────────────────────────────────
my $target_count = 0;
my $selected_index = 0;
my $new_pass     = 0;
my $new_fail     = 0;
my $new_skip     = 0;
my $new_perl_fail = 0;
my $new_perl_timeout = 0;
my $not_tested   = 0;
my $upgraded     = 0;   # FAIL→PASS transitions
my $regressed    = 0;   # PASS→FAIL transitions from explicit re-tests
my $record_pass_regressions = ($retest_age > 0 || $modules_arg ne '' || $sliding_window);
my @strict_failures;

for my $module (@selected) {
    die "Interrupted by SIGINT\n" if $interrupt_count;
    $selected_index++;
    my ($skip_target, $skip_reason) = should_skip_selected_module($module);
    if ($skip_target) {
        printf "[%d/%d] %s (%s; skipped)\n\n",
            $selected_index, scalar @selected, $module, $skip_reason;
        push @strict_failures, "$module: $skip_reason"
            if $strict_exit;
        next;
    }

    $target_count++;
    my ($module_timeout, $module_max_runtime) = effective_timeout_limits(
        $module, $timeout, $activity_grace, $max_runtime,
        \%MODULE_TIMEOUT_SECONDS,
    );
    my @cmd = jcpan_command_for($module);
    printf "[%d/%d] %s (soft timeout %ds, activity grace %ds, hard cap %s)\n",
        $selected_index, scalar @selected, command_label(@cmd),
        $module_timeout, $activity_grace,
        $module_max_runtime ? "${module_max_runtime}s" : 'disabled';
    print "  Host process snapshot before target: ",
        host_process_capacity_snapshot(), "\n"
        if $process_snapshots;

    my $start = time();
    my $log_path = log_path_for($module);
    my ($output_tail, $timed_out, $timeout_error) = run_with_timeout(
        \@cmd, $module_timeout, $log_path, $module_max_runtime,
        $process_snapshots,
    );
    print "  Host process snapshot after target: ",
        host_process_capacity_snapshot(), "\n"
        if $process_snapshots;

    my $elapsed = sprintf('%.1f', time() - $start);

    # Parse ALL module results from the output (target + deps)
    my @all_results = parse_all_module_results_from_file($log_path, \%dist_to_canonical_module);
    if (!@all_results && (!defined $log_path || !-s $log_path) && length $output_tail) {
        @all_results = parse_all_module_results($output_tail, \%dist_to_canonical_module);
    }

    if ($timed_out) {
        my $error = $timeout_error || "TIMEOUT (>${module_timeout}s)";
        my $selection = qr/^\h*Running (?:test|install) for module '[^']+'/m;
        if (!@all_results
            && !output_file_contains($log_path, $selection)
            && $output_tail !~ $selection) {
            # CPAN may still be reading its package index or initializing
            # before it starts processing any distribution.
            my $reason = "CPAN timed out before selecting a module: $error";
            print "  (not tested: $reason)\n\n";
            $not_tested++;
            push @strict_failures, "$module: $reason" if $strict_exit;
            next;
        }

        # A timed-out target may have results from dependencies. Keep them.
        record_target_timeout(\@all_results, $module, $error);
    }

    # A CPAN source download failure means no test result exists for the
    # selected distribution. Keep it out of the compatibility failure report
    # so a temporary network outage is not presented as a PerlOnJava defect.
    my $target_result = target_result_for_module(
        $module, \@all_results, \%module_to_dist,
    );
    my $download_error = !$target_result
        ? cpan_target_download_failure_from_file(
            $log_path, $module, $module_to_dist{$module},
        )
        : '';
    if ($download_error) {
        printf "  (not tested: CPAN could not download distribution: %s)\n\n",
            $download_error;
        $not_tested++;
        push @strict_failures, "$module: CPAN download failed ($download_error)"
            if $strict_exit;
        @all_results = grep { ($_->{module} // '') ne $module } @all_results;
        if (!@all_results) {
            next;
        }
    }

    # If nothing parsed, check for special cases before recording failure
    if (!@all_results && !$download_error) {
        my $unresolved_reason = cpan_unresolved_selector_reason_from_file($log_path, $module);
        if ($unresolved_reason) {
            printf "  (not tested: %s)\n\n", $unresolved_reason;
            push @strict_failures, "$module: $unresolved_reason" if $strict_exit;
            next;
        }
        if (output_file_contains($log_path, qr/\Q$module\E is up to date/)
            || $output_tail =~ /\Q$module\E is up to date/) {
            # Already installed, jcpan skipped it — not a failure
            printf "  (already installed, skipped)\n\n";
            push @strict_failures, "$module: NOT TESTED (already installed/up to date)"
                if $strict_exit;
            next;
        } else {
            # Check for PerlOnJava-specific errors in the raw output
            my $error = classify_output_error_from_file($log_path);
            $error = classify_output_error($output_tail)
                if $error eq 'No parseable output' && length $output_tail;
            push @all_results, {
                module => $module, status => 'FAIL',
                tests => undef, pass_count => undef,
                error => $error,
            };
        }
    }

    apply_standard_perl_oracle(\@all_results, $module_max_runtime)
        if $perl_oracle eq 'failures';

    if ($strict_exit && !$download_error) {
        my $target_result = target_result_for_module(
            $module, \@all_results, \%module_to_dist,
        );
        if (!$target_result || ($target_result->{status} // '') ne 'PASS') {
            my $status = $target_result ? ($target_result->{status} // 'UNKNOWN') : 'NOT TESTED';
            my $error = $target_result && ($target_result->{error} // '');
            push @strict_failures, "$module: $status" . ($error ? " ($error)" : '');
        }
    }

    my ($changes, $events, $diagnostics) = persist_module_results(
        \@all_results, $record_pass_regressions, $module, $log_path,
    );
    $new_pass  += $changes->{new_pass};
    $new_fail  += $changes->{new_fail};
    $new_skip  += $changes->{new_skip};
    $new_perl_fail += $changes->{new_perl_fail};
    $new_perl_timeout += $changes->{new_perl_timeout};
    $upgraded  += $changes->{upgraded};
    $regressed += $changes->{regressed};
    print "$_\n" for @$events;
    print "  log: $_\n" for archive_failure_diagnostics($diagnostics);

    printf "  (%ss, %d modules in output)\n\n", $elapsed, scalar @all_results;
}

# ──────────────────────────────────────────────────────────────────────
# Summary
# ──────────────────────────────────────────────────────────────────────
finalize_report_state();

print "=" x 70, "\n";
printf "This run:   %d targets | +%d pass | +%d fail | +%d skip | +%d Perl fail | +%d Perl timeout | %d upgraded (FAIL->PASS) | %d regressed (PASS->FAIL)\n",
    $target_count, $new_pass, $new_fail, $new_skip, $new_perl_fail, $new_perl_timeout, $upgraded, $regressed;
printf "Not tested: %d targets\n", $not_tested
    if $not_tested;
printf "Cumulative: %d pass | %d fail | %d skip | %d Perl fail | %d Perl timeout | %d total\n",
    scalar keys %pass_modules, scalar keys %fail_modules,
    scalar keys %skip_modules, scalar keys %perl_fail_modules, scalar keys %perl_timeout_modules,
    scalar(keys %pass_modules) + scalar(keys %fail_modules)
        + scalar(keys %skip_modules) + scalar(keys %perl_fail_modules) + scalar(keys %perl_timeout_modules);

print "\nReport: $report_md\n";
print "Logs:   $log_dir/\n";

if ($strict_exit && @strict_failures) {
    print "\nStrict target failures:\n";
    print "  - $_\n" for @strict_failures;
    exit 1;
}


# A timeout often leaves an open target test block in the log.  The parser can
# identify its module but can only classify it as "Unknown test outcome".  Do
# not let that placeholder hide the monitor's definitive timeout result.
sub record_target_timeout {
    my ($results, $module, $timeout_error) = @_;
    my ($target) = grep { ($_->{module} // '') eq $module } @$results;

    if (!$target) {
        push @$results, {
            module => $module, status => 'FAIL',
            tests => undef, pass_count => undef,
            error => $timeout_error,
        };
    } elsif (($target->{error} // '') eq 'Unknown test outcome') {
        $target->{status} = 'FAIL';
        $target->{tests} = undef;
        $target->{pass_count} = undef;
        $target->{error} = $timeout_error;
    }
}

# Run a standard-Perl oracle only for failures. CPAN resolves the module
# independently and runs its distribution tests with standard Perl. CPAN state,
# build trees, and installs are redirected to a disposable directory. A failed
# oracle moves the result into a separate report state; unavailable and timed-out
# oracle timeouts are recorded separately so shared non-PerlOnJava blockers can
# be distinguished from failures reproduced by standard Perl.
sub apply_standard_perl_oracle {
    my ($results, $target_hard_cap) = @_;
    return unless $results;

    for my $result (@$results) {
        next unless ($result->{status} // '') eq 'FAIL';
        my ($oracle_status, $oracle_log) = run_standard_perl_oracle(
            $result->{module}, $target_hard_cap,
        );
        $result->{perl_oracle_log} = $oracle_log if $oracle_log;
        if ($oracle_status eq 'FAIL') {
            $result->{status} = 'PERL_FAIL';
            $result->{reason} = 'Perl failed';
        } elsif ($oracle_status eq 'TIMEOUT') {
            $result->{status} = 'PERL_TIMEOUT';
            $result->{reason} = 'Standard Perl timed out';
        }
    }
}

sub run_standard_perl_oracle {
    my ($module, $target_hard_cap) = @_;
    my $cpan = File::Spec->catfile($Config{scriptdir}, 'cpan');
    return ('UNAVAILABLE', undef) unless -x $cpan;

    my $oracle_root = tempdir('perlonjava-cpan-oracle-XXXXXX', TMPDIR => 1, CLEANUP => 1);
    my $cpan_home = File::Spec->catdir($oracle_root, 'cpan-home');
    my $install_base = File::Spec->catdir($oracle_root, 'install');
    my $config_path = File::Spec->catfile($oracle_root, 'cpan-config.pm');
    make_path(
        $cpan_home,
        File::Spec->catdir($cpan_home, 'build'),
        File::Spec->catdir($cpan_home, 'sources'),
        File::Spec->catdir($cpan_home, 'prefs'),
        $install_base,
    );
    return ('UNAVAILABLE', undef)
        unless write_standard_perl_cpan_config($config_path, $cpan_home);

    my $log_path = File::Spec->catfile(
        $perl_oracle_log_dir,
        safe_log_name($module) . '.log',
    );
    $log_path = unique_archive_path($log_path) if -e $log_path;

    local $ENV{PERL_MM_OPT} = "INSTALL_BASE=$install_base";
    local $ENV{PERL_MB_OPT} = "--install_base $install_base";
    my $oracle_lib = File::Spec->catdir($install_base, 'lib', 'perl5');
    local $ENV{PERL5LIB} = defined $ENV{PERL5LIB} && length $ENV{PERL5LIB}
        ? "$oracle_lib:$ENV{PERL5LIB}"
        : $oracle_lib;

    my ($oracle_soft_timeout, $oracle_hard_cap) = effective_oracle_timeout_limits(
        $perl_oracle_timeout, $target_hard_cap,
    );
    my $command = standard_perl_cpan_command($cpan, $config_path, $module);
    return ('UNAVAILABLE', undef) unless $command;
    my ($output, $timed_out) = run_with_timeout(
        $command, $oracle_soft_timeout, $log_path, $oracle_hard_cap,
    );
    return ('TIMEOUT', $log_path) if $timed_out;

    my @results = parse_all_module_results_from_file(
        $log_path, \%dist_to_canonical_module);
    my $target = target_result_for_module($module, \@results, \%module_to_dist);
    return (($target->{status} // 'UNAVAILABLE'), $log_path) if $target;

    # CPAN.pm normally identifies the requested module in its output.  Do not
    # classify a partial/dependency-only log as a standard-Perl failure.
    return ('UNAVAILABLE', $log_path);
}

sub standard_perl_cpan_command {
    my ($cpan, $config_path, $module) = @_;
    return unless defined $cpan && length $cpan
        && defined $config_path && length $config_path
        && defined $module && $module =~ /\A[A-Za-z_]\w*(?:::\w+)*\z/;
    return [$cpan, '-j', $config_path, '-t', $module];
}

sub write_standard_perl_cpan_config {
    my ($path, $cpan_home) = @_;
    no warnings 'once';
    my $config = eval {
        require CPAN;
        require CPAN::HandleConfig;
        CPAN::HandleConfig->require_myconfig_or_config();
        $CPAN::Config;
    };
    return 0 unless ref($config) eq 'HASH';

    my %oracle_config = %$config;
    $oracle_config{cpan_home} = $cpan_home;
    $oracle_config{build_dir} = File::Spec->catdir($cpan_home, 'build');
    $oracle_config{keep_source_where} = File::Spec->catdir($cpan_home, 'sources');
    $oracle_config{prefs_dir} = File::Spec->catdir($cpan_home, 'prefs');
    $oracle_config{histfile} = File::Spec->catfile($cpan_home, 'histfile');

    my $old_umask = umask 0077;
    my $ok = eval {
        require Data::Dumper;
        open my $fh, '>', $path or die "cannot create isolated CPAN config: $!";
        my $dump = Data::Dumper->new([\%oracle_config])->Terse(1)->Dump;
        print {$fh} "\$CPAN::Config = $dump;\n1;\n"
            or die "cannot write isolated CPAN config: $!";
        close $fh or die "cannot close isolated CPAN config: $!";
        1;
    };
    umask $old_umask;
    return $ok ? 1 : 0;
}


# ══════════════════════════════════════════════════════════════════════
# Output parser — extracts per-module results from full jcpan output
#
# CPAN.pm output is NOT contiguous per module: it starts installing
# module A, discovers a dep B, switches to B, finishes B, then comes
# back to A.  So we use two strategies:
#
#  1) "Running make test for AUTHOR/Dist-Name-Ver.tar.gz" blocks —
#     these ARE contiguous and contain Files=/Result:/make test lines.
#     We map dist-name back to the module name.
#
#  2) "Running install for module 'Foo::Bar'" + configure failures —
#     catches modules that never reached the test phase.
# ══════════════════════════════════════════════════════════════════════

sub target_result_for_module {
    my ($module, $results, $module_to_dist) = @_;
    my ($exact) = grep { ($_->{module} // '') eq $module } @$results;
    return $exact if $exact;

    # CPAN's index can list an alias as the first package in a distribution,
    # so parsed results may use that name even when another package selected
    # the same distribution as the requested target.
    my $archive = $module_to_dist->{$module} // '';
    $archive =~ s{.*/}{};
    $archive =~ s/\.(?:tar\.gz|tgz)$//;
    return unless length $archive;
    my ($by_dist) = grep { ($_->{dist} // '') eq $archive } @$results;
    return $by_dist;
}

sub parse_all_module_results {
    my ($output, $canonical_modules) = @_;
    my @results;
    my %seen;   # module => 1, to avoid duplicates

    # --- Pass 1: map dist paths to module names ---
    # "Running install for module 'Foo::Bar'" is followed later by
    # "Configuring A/AU/AUTHOR/Foo-Bar-1.0.tar.gz with ..."
    my %dist_to_mod;   # "Foo-Bar-1.0" => "Foo::Bar"
    my $last_mod;
    for my $line (split /\n/, $output) {
        if ($line =~ /Running (?:test|install) for module '([^']+)'/) {
            $last_mod = $1;
        }
        # The checksum line directly follows CPAN's module selection.  Keep
        # that association: dependency discovery can change $last_mod before
        # CPAN later returns to configure the original distribution.
        if ($last_mod && $line =~ m{Checksum for \S+/(\S+)\.(?:tar\.gz|tgz)}) {
            $dist_to_mod{$1} //= $last_mod;
        }
        # "Configuring A/AU/AUTHOR/Dist-Name-1.0.tar.gz with ..."
        if ($last_mod && $line =~ m{Configuring \S+/(\S+)\.(?:tar\.gz|tgz)}) {
            $dist_to_mod{$1} //= $last_mod;
        }
    }

    # --- Pass 2: parse "Running make test for ..." blocks ---
    # These are contiguous and contain the actual test results.
    # Format: "Running make test for AUTHOR/Dist-Name-1.0.tar.gz"
    # (also: "Running Build test for ...")
    my @test_blocks;
    {
        my $cur_dist;
        my $cur_text = '';
        for my $line (split /\n/, $output) {
            if ($line =~ m{Running (?:make|Build) test for \S+/(\S+)\.(?:tar\.gz|tgz)}) {
                if ($cur_dist) {
                    push @test_blocks, { dist => $cur_dist, text => $cur_text };
                }
                $cur_dist = $1;
                $cur_text = "$line\n";
            } elsif ($cur_dist) {
                $cur_text .= "$line\n";
                # End block on the definitive "make test -- OK/NOT OK" line
                if ($line =~ /(?:make|Build) test -- (?:OK|NOT OK)/) {
                    push @test_blocks, { dist => $cur_dist, text => $cur_text };
                    $cur_dist = undef;
                    $cur_text = '';
                }
            }
        }
        # Save final block if still open
        if ($cur_dist) {
            push @test_blocks, { dist => $cur_dist, text => $cur_text };
        }
    }

    for my $block (@test_blocks) {
        my $dist = $block->{dist};
        my $text = $block->{text};
        # The requested package can be an alias exported by a distribution.
        # Prefer the canonical package from the CPAN index for reporting.
        my $mod  = ($canonical_modules && $canonical_modules->{$dist})
            || $dist_to_mod{$dist};

        # If we couldn't map dist→module, derive from dist name
        unless ($mod) {
            ($mod = $dist) =~ s/-[\d.]+$//;   # strip version
            $mod =~ s/-/::/g;                  # Foo-Bar → Foo::Bar
        }
        # jcpan can install a missing test prerequisite and retry this same
        # distribution. The later test block is authoritative, so replace an
        # earlier result instead of preserving a stale first-attempt failure.
        if ($seen{$mod}) {
            @results = grep { ($_->{module} // '') ne $mod } @results;
            delete $seen{$mod};
        }
        $seen{$mod} = 1;

        my %r = (
            module     => $mod,
            dist       => $dist,
            status     => 'UNKNOWN',
            tests      => undef,
            pass_count => undef,
            error      => '',
            reason     => '',
        );

        my $total_tests = 0;

        if ($text =~ /Files=\d+, Tests=(\d+)/) {
            $total_tests = $1;
        }

        my %failure_counts = parse_harness_failure_counts($text);

        if (($text =~ /All tests successful/
                || $text =~ /Result: PASS/
                || $text =~ /(?:make|Build) test -- OK/)
            && $text !~ /Result: FAIL/
            && $text !~ /(?:make|Build) test -- NOT OK/) {
            $r{status}     = 'PASS';
            $r{tests}      = $total_tests || undef;
            $r{pass_count} = $total_tests || undef;
            push @results, \%r;
            next;
        }

        if (is_bundled_skip_output($text)) {
            $r{status} = 'SKIP';
            $r{reason} = 'bundled';
            push @results, \%r;
            next;
        }

        if (is_perlonjava_distropref_skip_output($text)) {
            $r{status} = 'SKIP';
            $r{reason} = 'distroprefs';
            push @results, \%r;
            next;
        }

        if ($text =~ /Result: FAIL/ || $text =~ /(?:make|Build) test -- NOT OK/) {
            $r{status} = 'FAIL';
            if ($total_tests > 0) {
                $r{tests} = $total_tests;
                if (defined $failure_counts{subtests_failed}
                    && defined $failure_counts{subtests_total}) {
                    $r{pass_count} = $failure_counts{subtests_failed} > 0
                        ? $failure_counts{subtests_total} - $failure_counts{subtests_failed}
                        : undef;
                }
            }

            $r{error} = format_harness_failure_error(%failure_counts);

            if ($text =~ /XS module not supported on PerlOnJava|Can't load loadable object for module/i) {
                $r{error} = 'XS unsupported';
            } elsif (!$r{error}) {
                if ($text =~ /Can't locate (\S+\.pm)/m) {
                    $r{error} = "Missing: $1";
                } elsif ($text =~ /StackOverflowError/) {
                    $r{error} = 'StackOverflowError';
                } elsif ($text =~ /OutOfMemoryError/) {
                    $r{error} = 'OutOfMemoryError';
                } elsif ($text =~ /syntax error/i) {
                    $r{error} = 'Syntax error';
                }
            }
            push @results, \%r;
            next;
        }

        # Fallback
        $r{status} = 'FAIL';
        $r{error}  = 'Unknown test outcome';
        push @results, \%r;
    }

    # --- Pass 3: catch modules that never reached the test phase ---
    # (configure failures, build failures, etc.)
    my %pending_skip;
    my %xs_unsupported;
    my %dependency_failures;
    $last_mod = undef;
    for my $line (split /\n/, $output) {
        if ($line =~ /Running (?:test|install) for module '([^']+)'/) {
            $last_mod = $1;
        }
        # CPAN resumes the parent distribution after processing dependencies
        # without necessarily repeating "Running test for module".  Associate
        # its archive path with the module recorded during Pass 1 so a later
        # configure/build failure is not charged to the last dependency.
        if ($line =~ m{(?:Configuring|Running (?:make|Build) for) \S+/(\S+)\.(?:tar\.gz|tgz)}) {
            $last_mod = ($canonical_modules && $canonical_modules->{$1})
                || $dist_to_mod{$1}
                if $dist_to_mod{$1} || ($canonical_modules && $canonical_modules->{$1});
        }
        if ($line =~ m{Running (?:make|Build) test for \S+/(\S+)\.(?:tar\.gz|tgz)}) {
            $last_mod = ($canonical_modules && $canonical_modules->{$1})
                || $dist_to_mod{$1}
                if $dist_to_mod{$1} || ($canonical_modules && $canonical_modules->{$1});
        }

        my ($marker, $marked_module, $dependency)
            = failure_marker_from_log_line($line, $last_mod);
        if ($marker && $marked_module) {
            if ($marker eq 'XS unsupported') {
                $xs_unsupported{$marked_module} = 1;
            } elsif ($marker eq 'Dependency fail') {
                $dependency_failures{$marked_module} = $dependency;
            }
        }

        record_perl_prerequisite_failure(
            $line, \%dist_to_mod, $canonical_modules, \%seen, \@results,
        );

        # CPAN reports an archive extraction failure before any build or test
        # block exists. Keep it as a target failure so the Perl oracle can
        # classify the same unarchive outcome.
        if ($last_mod && !$seen{$last_mod}
            && $line =~ /Had problems unarchiving/) {
            $seen{$last_mod}++;
            push @results, {
                module => $last_mod, status => 'FAIL',
                tests => undef, pass_count => undef,
                error => 'Unarchive failed', reason => '',
            };
        }
        # CPAN reports a recursive resolver failure before any build or test
        # block exists. Keep it as a target failure so the Perl oracle can
        # classify the same resolver outcome.
        if ($last_mod && !$seen{$last_mod}
            && $line =~ /\[depend\]\s*--\s*NOT OK/i) {
            $seen{$last_mod}++;
            push @results, {
                module => $last_mod, status => 'FAIL',
                tests => undef, pass_count => undef,
                error => 'Dependency resolution failed', reason => '',
            };
        }

        # Configure failed
        if ($last_mod && !$seen{$last_mod}
            && $line =~ /(?:Makefile\.PL|Build\.PL) -- NOT OK/) {
            $seen{$last_mod}++;
            my %r = (
                module => $last_mod, status => 'FAIL',
                tests => undef, pass_count => undef,
                error => 'Configure failed', reason => '',
            );
            push @results, \%r;
        }

        # Build failed (not test — that's caught in Pass 2)
        if ($last_mod && !$seen{$last_mod}
            && is_module_build_failure($line)) {
            $seen{$last_mod}++;
            my %r = (
                module => $last_mod, status => 'FAIL',
                tests => undef, pass_count => undef,
                error => 'Build failed', reason => '',
            );
            push @results, \%r;
        }

        # CPAN distributions without a Makefile.PL can fail in the ordinary
        # make phase. This is distinct from "make test -- NOT OK", which is
        # handled by the test-block parser above.
        if ($last_mod && !$seen{$last_mod}
            && $line =~ /\bmake -- NOT OK/) {
            $seen{$last_mod}++;
            my %r = (
                module => $last_mod, status => 'FAIL',
                tests => undef, pass_count => undef,
                error => 'Make failed', reason => '',
            );
            push @results, \%r;
        }

        # Bundled primary modules generate a no-op test target. Some CPAN
        # output shapes may omit the standard make-test block, so keep this
        # fallback too. Defer recording until after the scan so a later
        # configure/build failure still wins.
        $pending_skip{$last_mod} = 'bundled'
            if $last_mod && !$seen{$last_mod} && is_bundled_skip_output($line);

        $pending_skip{$last_mod} ||= 'distroprefs'
            if $last_mod && !$seen{$last_mod} && is_perlonjava_distropref_skip_output($line);
    }

    for my $mod (sort keys %pending_skip) {
        next if $seen{$mod}++;
        my %r = (
            module => $mod, status => 'SKIP',
            tests => undef, pass_count => undef,
            error => '', reason => $pending_skip{$mod},
        );
        push @results, \%r;
    }

    apply_failure_markers_to_results(\@results, \%xs_unsupported, \%dependency_failures);

    return @results;
}

sub parse_all_module_results_from_file {
    my ($path, $canonical_modules) = @_;
    return () unless defined $path && -f $path;

    # Pass 1: map dist paths to module names.
    my %dist_to_mod;
    my $last_mod;
    if (open my $fh, '<', $path) {
        while (my $line = <$fh>) {
            if ($line =~ /Running (?:test|install) for module '([^']+)'/) {
                $last_mod = $1;
            }
            if ($last_mod && $line =~ m{Checksum for \S+/(\S+)\.(?:tar\.gz|tgz)}) {
                $dist_to_mod{$1} //= $last_mod;
            }
            if ($last_mod && $line =~ m{Configuring \S+/(\S+)\.(?:tar\.gz|tgz)}) {
                $dist_to_mod{$1} //= $last_mod;
            }
        }
        close $fh;
    } else {
        warn "Cannot read log '$path': $!\n";
        return ();
    }

    # Pass 2: parse contiguous "Running make/Build test for ..." blocks
    # without retaining the whole block in memory.
    my @results;
    my %seen;
    my $block;
    if (open my $fh, '<', $path) {
        while (my $line = <$fh>) {
            if ($line =~ m{Running (?:make|Build) test for \S+/(\S+)\.(?:tar\.gz|tgz)}) {
                finish_streamed_test_block($block, \%dist_to_mod, \%seen, \@results, $canonical_modules)
                    if $block;
                $block = new_streamed_test_block($1);
                update_streamed_test_block($block, $line);
            } elsif ($block) {
                update_streamed_test_block($block, $line);
                if ($line =~ /(?:make|Build) test -- (?:OK|NOT OK)/) {
                    finish_streamed_test_block($block, \%dist_to_mod, \%seen, \@results, $canonical_modules);
                    $block = undef;
                }
            }
        }
        finish_streamed_test_block($block, \%dist_to_mod, \%seen, \@results, $canonical_modules)
            if $block;
        close $fh;
    } else {
        warn "Cannot read log '$path': $!\n";
        return @results;
    }

    # Pass 3: catch modules that never reached the test phase.
    my %pending_skip;
    my %xs_unsupported;
    my %dependency_failures;
    $last_mod = undef;
    if (open my $fh, '<', $path) {
        while (my $line = <$fh>) {
            if ($line =~ /Running (?:test|install) for module '([^']+)'/) {
                $last_mod = $1;
            }
            # See the equivalent Pass 3 association in
            # parse_all_module_results: a parent archive can resume after a
            # dependency without another module-selection line.
            if ($line =~ m{(?:Configuring|Running (?:make|Build) for) \S+/(\S+)\.(?:tar\.gz|tgz)}) {
                $last_mod = ($canonical_modules && $canonical_modules->{$1})
                    || $dist_to_mod{$1}
                    if $dist_to_mod{$1} || ($canonical_modules && $canonical_modules->{$1});
            }
            if ($line =~ m{Running (?:make|Build) test for \S+/(\S+)\.(?:tar\.gz|tgz)}) {
                $last_mod = ($canonical_modules && $canonical_modules->{$1})
                    || $dist_to_mod{$1}
                    if $dist_to_mod{$1} || ($canonical_modules && $canonical_modules->{$1});
            }

            my ($marker, $marked_module, $dependency)
                = failure_marker_from_log_line($line, $last_mod);
            if ($marker && $marked_module) {
                if ($marker eq 'XS unsupported') {
                    $xs_unsupported{$marked_module} = 1;
                } elsif ($marker eq 'Dependency fail') {
                    $dependency_failures{$marked_module} = $dependency;
                }
            }

            record_perl_prerequisite_failure(
                $line, \%dist_to_mod, $canonical_modules, \%seen, \@results,
            );

            if ($last_mod && !$seen{$last_mod}
                && $line =~ /Had problems unarchiving/) {
                $seen{$last_mod}++;
                push @results, {
                    module => $last_mod, status => 'FAIL',
                    tests => undef, pass_count => undef,
                    error => 'Unarchive failed', reason => '',
                };
            }

            if ($last_mod && !$seen{$last_mod}
                && $line =~ /\[depend\]\s*--\s*NOT OK/i) {
                $seen{$last_mod}++;
                push @results, {
                    module => $last_mod, status => 'FAIL',
                    tests => undef, pass_count => undef,
                    error => 'Dependency resolution failed', reason => '',
                };
            }

            if ($last_mod && !$seen{$last_mod}
                && $line =~ /(?:Makefile\.PL|Build\.PL) -- NOT OK/) {
                $seen{$last_mod}++;
                my %r = (
                    module => $last_mod, status => 'FAIL',
                    tests => undef, pass_count => undef,
                    error => 'Configure failed', reason => '',
                );
                push @results, \%r;
            }

            if ($last_mod && !$seen{$last_mod}
                && is_module_build_failure($line)) {
                $seen{$last_mod}++;
                my %r = (
                    module => $last_mod, status => 'FAIL',
                    tests => undef, pass_count => undef,
                    error => 'Build failed', reason => '',
                );
                push @results, \%r;
            }

            # CPAN distributions without a Makefile.PL can fail in the
            # ordinary make phase. Do not match "make test -- NOT OK" here;
            # test-phase failures are parsed as contiguous test blocks.
            if ($last_mod && !$seen{$last_mod}
                && $line =~ /\bmake -- NOT OK/) {
                $seen{$last_mod}++;
                my %r = (
                    module => $last_mod, status => 'FAIL',
                    tests => undef, pass_count => undef,
                    error => 'Make failed', reason => '',
                );
                push @results, \%r;
            }

            $pending_skip{$last_mod} = 'bundled'
                if $last_mod && !$seen{$last_mod} && is_bundled_skip_output($line);

            $pending_skip{$last_mod} ||= 'distroprefs'
                if $last_mod && !$seen{$last_mod} && is_perlonjava_distropref_skip_output($line);
        }
        close $fh;
    }

    for my $mod (sort keys %pending_skip) {
        next if $seen{$mod}++;
        my %r = (
            module => $mod, status => 'SKIP',
            tests => undef, pass_count => undef,
            error => '', reason => $pending_skip{$mod},
        );
        push @results, \%r;
    }

    apply_failure_markers_to_results(\@results, \%xs_unsupported, \%dependency_failures);

    return @results;
}

sub new_streamed_test_block {
    my ($dist) = @_;
    return {
        dist                 => $dist,
        total_tests          => 0,
        failure_counts       => {},
        all_tests_successful => 0,
        result_pass          => 0,
        result_fail          => 0,
        test_ok              => 0,
        test_not_ok          => 0,
        bundled_skip         => 0,
        distropref_skip      => 0,
        missing_pm           => undef,
        stack_overflow       => 0,
        out_of_memory        => 0,
        syntax_error         => 0,
        xs_unsupported       => 0,
    };
}

sub update_streamed_test_block {
    my ($block, $line) = @_;
    return unless $block;

    if ($line =~ /Files=\d+, Tests=(\d+)/) {
        $block->{total_tests} = $1;
    }

    update_harness_failure_counts_from_line($block->{failure_counts}, $line);

    $block->{all_tests_successful} = 1 if $line =~ /All tests successful/;
    $block->{result_pass}          = 1 if $line =~ /Result: PASS/;
    $block->{result_fail}          = 1 if $line =~ /Result: FAIL/;
    $block->{test_ok}              = 1 if $line =~ /(?:make|Build) test -- OK/;
    $block->{test_not_ok}          = 1 if $line =~ /(?:make|Build) test -- NOT OK/;
    $block->{bundled_skip}         = 1 if is_bundled_skip_output($line);
    $block->{distropref_skip}      = 1 if is_perlonjava_distropref_skip_output($line);
    $block->{stack_overflow}       = 1 if $line =~ /StackOverflowError/;
    $block->{out_of_memory}        = 1 if $line =~ /OutOfMemoryError/;
    $block->{syntax_error}         = 1 if $line =~ /syntax error/i;
    $block->{xs_unsupported}       = 1
        if $line =~ /XS module not supported on PerlOnJava|Can't load loadable object for module/i;

    if (!defined $block->{missing_pm} && $line =~ /Can't locate (\S+\.pm)/) {
        $block->{missing_pm} = $1;
    }
}

sub update_harness_failure_counts_from_line {
    my ($counts, $line) = @_;
    my $summary = 0;

    if ($line =~ /Failed\s+(\d+)\/(\d+)\s+test programs?\.\s+(\d+)\/(\d+)\s+subtests failed\./) {
        @{$counts}{qw(test_programs_failed test_programs_total subtests_failed subtests_total)}
            = ($1, $2, $3, $4);
        $summary = 1;
    } else {
        if ($line =~ /Failed\s+(\d+)\/(\d+)\s+test programs?\./) {
            @{$counts}{qw(test_programs_failed test_programs_total)} = ($1, $2);
        }
        if ($line =~ /(\d+)\/(\d+)\s+subtests failed\./) {
            @{$counts}{qw(subtests_failed subtests_total)} = ($1, $2);
        }
    }

    if (!$summary && !defined $counts->{subtests_failed}
        && $line =~ /Failed\s+(\d+)\/(\d+)\s+subtests\b/) {
        $counts->{subtests_failed_in_files} += $1;
    }
}

sub finish_streamed_test_block {
    my ($block, $dist_to_mod, $seen, $results, $canonical_modules) = @_;
    return unless $block && $block->{dist};

    my $dist = $block->{dist};
    # Prefer the canonical package from the CPAN index; the requested module
    # may merely be an alias included in the distribution.
    my $mod  = ($canonical_modules && $canonical_modules->{$dist})
        || $dist_to_mod->{$dist};
    unless ($mod) {
        ($mod = $dist) =~ s/-[\d.]+$//;
        $mod =~ s/-/::/g;
    }
    # Keep the final result when jcpan retries a distribution after installing
    # a missing test prerequisite.  The first attempt is not authoritative.
    if ($seen->{$mod}) {
        @$results = grep { ($_->{module} // '') ne $mod } @$results;
        delete $seen->{$mod};
    }
    $seen->{$mod} = 1;

    my %r = (
        module     => $mod,
        dist       => $dist,
        status     => 'UNKNOWN',
        tests      => undef,
        pass_count => undef,
        error      => '',
        reason     => '',
    );

    my $total_tests = $block->{total_tests} || 0;

    if (($block->{all_tests_successful}
            || $block->{result_pass}
            || $block->{test_ok})
        && !$block->{result_fail}
        && !$block->{test_not_ok}) {
        $r{status}     = 'PASS';
        $r{tests}      = $total_tests || undef;
        $r{pass_count} = $total_tests || undef;
        push @$results, \%r;
        return;
    }

    if ($block->{bundled_skip}) {
        $r{status} = 'SKIP';
        $r{reason} = 'bundled';
        push @$results, \%r;
        return;
    }

    if ($block->{distropref_skip}) {
        $r{status} = 'SKIP';
        $r{reason} = 'distroprefs';
        push @$results, \%r;
        return;
    }

    if ($block->{result_fail} || $block->{test_not_ok}) {
        $r{status} = 'FAIL';
        if ($total_tests > 0) {
            $r{tests} = $total_tests;
            my $counts = $block->{failure_counts};
            if (defined $counts->{subtests_failed}
                && defined $counts->{subtests_total}) {
                $r{pass_count} = $counts->{subtests_failed} > 0
                    ? $counts->{subtests_total} - $counts->{subtests_failed}
                    : undef;
            }
        }

        $r{error} = format_harness_failure_error(%{$block->{failure_counts}});

        if ($block->{xs_unsupported}) {
            $r{error} = 'XS unsupported';
        } elsif (!$r{error}) {
            if (defined $block->{missing_pm}) {
                $r{error} = "Missing: $block->{missing_pm}";
            } elsif ($block->{stack_overflow}) {
                $r{error} = 'StackOverflowError';
            } elsif ($block->{out_of_memory}) {
                $r{error} = 'OutOfMemoryError';
            } elsif ($block->{syntax_error}) {
                $r{error} = 'Syntax error';
            }
        }
        push @$results, \%r;
        return;
    }

    $r{status} = 'FAIL';
    $r{error}  = 'Unknown test outcome';
    push @$results, \%r;
}

sub record_perl_prerequisite_failure {
    my ($line, $dist_to_mod, $canonical_modules, $seen, $results) = @_;

    # The terminal diagnostic identifies the archive even when the most recent
    # module selection was for one of its prerequisites.
    my ($dist) = $line =~ m{
        \A \h* \S+/ ([^/\s]+) \.(?:tar\.gz|tgz)
        \h+ requires\ perl\ '[^'\r\n]+' (?:\ for\ testing)?;
        \h+ you\ have\ only\ [0-9.]+; \h+ giving\ up \s* \z
    }x;
    return unless defined $dist;
    my $module = ($canonical_modules && $canonical_modules->{$dist})
        || $dist_to_mod->{$dist};
    return unless $module && !$seen->{$module}++;

    push @$results, {
        module => $module, dist => $dist, status => 'FAIL',
        tests => undef, pass_count => undef,
        error => 'Perl prerequisite not satisfied', reason => '',
    };
}

sub is_module_build_failure {
    my ($line) = @_;
    return $line =~ m{
        \A \h* ["']? (?: [^\r\n]* [\\/] )?
        (?: jperl(?:-exec)? | perl(?:[0-9]+(?:\.[0-9]+)*)? )
        (?:\.(?:exe|bat))? ["']? \h+ Build\ --\ NOT\ OK \s* \z
    }ix;
}

sub is_bundled_skip_output {
    my ($text) = @_;
    return 1 if $text =~ /PerlOnJava:\s+.+?\s+is bundled in the JAR;\s+skipping upstream test suite/i;
    return 1 if $text =~ /NOTE:\s+\S+\.pm\s+is bundled;\s+upstream test suite will be skipped/i;
    return 0;
}

sub is_perlonjava_distropref_skip_output {
    my ($text) = @_;
    return $text =~ /PERLONJAVA_SKIP -- (?:configure|make|test|install) phase skipped/ ? 1 : 0;
}

sub parse_harness_failure_counts {
    my ($text) = @_;
    my %counts;

    if ($text =~ /Failed\s+(\d+)\/(\d+)\s+test programs?\.\s+(\d+)\/(\d+)\s+subtests failed\./) {
        @counts{qw(test_programs_failed test_programs_total subtests_failed subtests_total)}
            = ($1, $2, $3, $4);
        return %counts;
    }

    if ($text =~ /Failed\s+(\d+)\/(\d+)\s+test programs?\./) {
        @counts{qw(test_programs_failed test_programs_total)} = ($1, $2);
    }
    if ($text =~ /(\d+)\/(\d+)\s+subtests failed\./) {
        @counts{qw(subtests_failed subtests_total)} = ($1, $2);
    }

    if (!defined $counts{subtests_failed}) {
        my $failed_in_files = 0;
        while ($text =~ /Failed\s+(\d+)\/(\d+)\s+subtests\b/g) {
            $failed_in_files += $1;
        }
        $counts{subtests_failed_in_files} = $failed_in_files
            if $failed_in_files;
    }

    return %counts;
}

sub format_harness_failure_error {
    my (%counts) = @_;
    my ($subtest_part, $program_part);

    if (defined $counts{subtests_failed} && defined $counts{subtests_total}) {
        $subtest_part = sprintf('%d/%d subtests failed',
            $counts{subtests_failed}, $counts{subtests_total});
    } elsif (defined $counts{subtests_failed_in_files}) {
        $subtest_part = sprintf('%d subtests failed in test files',
            $counts{subtests_failed_in_files});
    }

    if (defined $counts{test_programs_failed} && defined $counts{test_programs_total}) {
        $program_part = sprintf('%d/%d test programs failed',
            $counts{test_programs_failed}, $counts{test_programs_total});
    }

    my @parts;
    if (($counts{subtests_failed} // 0) == 0 && defined $program_part) {
        @parts = grep { defined } ($program_part, $subtest_part);
    } else {
        @parts = grep { defined } ($subtest_part, $program_part);
    }

    return join('; ', @parts);
}

sub result_count_label {
    my ($r) = @_;
    return undef unless defined $r->{tests} && $r->{tests} ne '';
    return undef unless defined $r->{pass_count} && $r->{pass_count} ne '';
    return "$r->{pass_count}/$r->{tests}";
}


# ══════════════════════════════════════════════════════════════════════
# Helpers
# ══════════════════════════════════════════════════════════════════════

# Convert a CPAN archive basename to its distribution's canonical module name.
# CPAN uses both "Name-1.2" and "Name-v1.2" archive version forms; the latter
# must remove the v-prefix before converting distribution separators to ::.
sub canonical_module_for_archive {
    my ($archive) = @_;
    my $canonical = $archive;
    $canonical =~ s/-v?\d[\d._-]*$//;
    $canonical =~ s/-/::/g;
    return $canonical;
}

# Resolve a historical result key that is actually a CPAN archive basename.
# Keep real module names untouched; only migrate names that the live index
# positively maps to an archive.
sub normalize_report_module_aliases {
    my ($records, $module_to_dist, $archive_to_canonical_module) = @_;
    for my $module (keys %$records) {
        next if exists $module_to_dist->{$module};
        my $canonical = $archive_to_canonical_module->{$module}
            || canonical_module_for_report_name(
                $module, $module_to_dist, $archive_to_canonical_module,
            );
        next unless defined $canonical && length $canonical;

        if (!exists $records->{$canonical}
            || (($records->{$module}{date} // '') gt ($records->{$canonical}{date} // ''))) {
            $records->{$canonical} = $records->{$module};
        }
        delete $records->{$module};
    }
}

# A report can outlive a package rename within a distribution. If its old
# module name is no longer in 02packages, use the conventional module-to-dist
# spelling only when it identifies exactly one currently indexed archive.
sub canonical_module_for_report_name {
    my ($module, $module_to_dist, $archive_to_canonical_module) = @_;
    return undef if exists $module_to_dist->{$module};
    return undef unless defined $module && length $module;

    my $dist_prefix = $module;
    $dist_prefix =~ s/::/-/g;
    my @matches = grep { /^\Q$dist_prefix\E-(?:v?\d)/ }
        keys %$archive_to_canonical_module;
    return undef unless @matches == 1;

    return $archive_to_canonical_module->{$matches[0]};
}

# CPAN namespace resolution errors happen before any build or tests. Treat a
# selected module that CPAN cannot expand as not tested, so it cannot become a
# synthetic FAIL/REGRESS when there is no parseable test block.
sub cpan_unresolved_selector_reason_from_file {
    my ($path, $module) = @_;
    return '' unless defined $path && -f $path && defined $module;
    open my $fh, '<', $path or return '';
    while (my $line = <$fh>) {
        if ($line =~ /Could not expand \[\Q$module\E\]/i
            || $line =~ /Skipping \Q$module\E because I couldn't find a matching namespace/i) {
            close $fh;
            return 'CPAN could not resolve module selector';
        }
    }
    close $fh;
    return '';
}

# Recognize a failed fetch of the selected distribution before the test block
# starts. Requiring CPAN's "Giving up on" line for that archive avoids turning
# unrelated dependency/network messages into a false target classification.
sub cpan_target_download_failure_from_file {
    my ($path, $module, $distribution) = @_;
    return '' unless defined $path && -f $path && defined $module;

    my $archive = '';
    if (defined $distribution && length $distribution) {
        ($archive) = $distribution =~ m{([^/]+\.(?:tar\.gz|tgz))$};
    }
    return '' unless length $archive;

    open my $fh, '<', $path or return '';
    my $fetch_error = '';
    my $target_fetch_abandoned = 0;
    while (my $line = <$fh>) {
        if ($line =~ /HTTP::Tiny failed with an internal error:\s*(.+)/i
            || $line =~ /(?:Could not connect|Connection timed out|No route to host|Network is unreachable)\b[: ]*(.*)/i) {
            $fetch_error = $1 || 'network error';
            $fetch_error =~ s/\s+$//;
        }
        if ($fetch_error && $line =~ /Giving up on ['"]?[^\s'" ]*\Q$archive\E['"]?/i) {
            $target_fetch_abandoned = 1;
            last;
        }
    }
    close $fh;
    return '' unless $target_fetch_abandoned;
    $fetch_error =~ s/\s*\z//;
    return $fetch_error || 'source download failed';
}

# Parse --modules argument: either comma-separated list or file path
sub parse_module_list {
    my ($arg) = @_;
    my @modules;

    if (-f $arg) {
        open my $fh, '<', $arg or die "Cannot read module list file '$arg': $!\n";
        while (<$fh>) {
            chomp;
            s/^\s+|\s+$//g;  # trim whitespace
            next if !$_ || /^#/;  # skip empty lines and comments
            push @modules, $_;
        }
        close $fh;
    } else {
        # Treat as comma-separated list
        @modules = split /,/, $arg;
        for my $m (@modules) {
            $m =~ s/^\s+|\s+$//g;  # trim whitespace
        }
    }

    die "No modules specified in '$arg'\n" unless @modules;
    return @modules;
}

sub jcpan_command_for {
    my ($module) = @_;
    my @cmd = ($jcpan);
    push @cmd, '--jobs', $jcpan_jobs if $jcpan_jobs > 1;
    push @cmd, '-t' unless $install;
    push @cmd, $module;
    return @cmd;
}

sub command_label {
    return join ' ', map { command_arg_label($_) } @_;
}

sub command_arg_label {
    my ($arg) = @_;
    return "''" if !defined($arg) || $arg eq '';
    return $arg if $arg =~ /\A[A-Za-z0-9_:\.\/=+-]+\z/;
    $arg =~ s/'/'"'"'/g;
    return "'$arg'";
}

# Capture total and current-user process counts for capacity-sensitive gates.
# Keep this opt-in because collecting a snapshot starts `ps` and ordinary
# random-tester runs do not need the extra process or log output.
sub host_process_capacity_snapshot {
    my $ps;
    my $opened;
    {
        local $SIG{__WARN__} = sub {
            warn @_ unless $_[0] =~ /^Can't exec "ps":/;
        };
        $opened = open $ps, '-|', 'ps', '-axo', 'uid=,pid=';
    }
    return 'unavailable (could not start ps)' unless $opened;

    my @rows = <$ps>;
    my $status = close $ps;
    return format_host_process_capacity_snapshot(\@rows, $<, $status);
}

sub format_host_process_capacity_snapshot {
    my ($rows, $real_uid, $ps_succeeded) = @_;
    return 'unavailable (ps failed)' unless $ps_succeeded;

    my ($total, $user_total) = (0, 0);
    for my $row (@$rows) {
        my ($uid, $pid) = split ' ', $row;
        next unless defined $uid && defined $pid;
        $total++;
        $user_total++ if $uid == $real_uid;
    }
    return "total=$total, uid=$real_uid, user_total=$user_total";
}

# Run a command with a progress-aware timeout.  The per-module timeout is a
# soft wall clock: after it expires, output activity can keep the run alive
# until --max-runtime (default 90 minutes) or --activity-grace idle seconds.
# Once timed out, the process group is killed.  Commands such as CPAN.pm can
# daemonize a worker which leaves that group but keeps our output pipe open;
# pipe-writer discovery makes that worker part of this run's cleanup too.
# Returns ($output, $timed_out, $timeout_error).
sub run_with_timeout {
    my ($cmd, $secs, $log_path, $hard_cap, $take_process_snapshots) = @_;
    my @cmd = ref($cmd) eq 'ARRAY' ? @$cmd : ('/bin/sh', '-c', $cmd);
    $hard_cap = $max_runtime unless defined $hard_cap;

    my $output          = '';
    my $timed_out       = 0;
    my $timeout_error   = '';
    my %run_descendants = ();

    pipe(my $pipe, my $writer) or do {
        warn "pipe failed: $!\n";
        return ('', 0, '');
    };

    my $pid = fork();
    if (!defined $pid) {
        warn "fork failed: $!\n";
        close $pipe;
        close $writer;
        return ('', 0, '');
    }

    if ($pid == 0) {
        close $pipe;
        # Child: run in its own process group so kill(-pid) reaches
        # the entire tree (jcpan → jperl → java, make, etc.)
        setpgrp(0, 0);
        open STDOUT, '>&', $writer or exit 127;
        open STDERR, '>&', \*STDOUT;
        close $writer;
        exec @cmd or do {
            print STDERR "exec failed for " . command_label(@cmd) . ": $!\n";
            exit 127;
        };
    }

    close $writer;

    my $log_fh;
    if (defined $log_path) {
        if (open my $fh, '>', $log_path) {
            binmode $fh;
            $log_fh = $fh;
        } else {
            warn "Cannot write log '$log_path': $!\n";
        }
    }

    my $selector      = IO::Select->new($pipe);
    my $start         = time();
    my $last_output   = $start;
    my $soft_deadline = $start + $secs;
    my $next_progress = $progress_interval ? $start + $progress_interval : 0;
    my $pipe_open     = 1;
    my $child_done    = 0;
    my $term_sent_at  = 0;
    my $kill_sent     = 0;
    my $interrupted   = 0;

    while ($pipe_open || !$child_done) {
        my $now = time();

        if ($interrupt_count && !$interrupted) {
            $interrupted = 1;
            $term_sent_at = $now;
            note_run_processes($pid, $pipe, \%run_descendants);
            terminate_process_group($pid, 'TERM');
        }
        if ($interrupt_count > 1 && $interrupted && !$kill_sent) {
            note_run_processes($pid, $pipe, \%run_descendants);
            terminate_process_group($pid, 'KILL');
            cleanup_run_processes(\%run_descendants);
            $kill_sent = 1;
        }

        if (!$timed_out) {
            if ($hard_cap && ($now - $start) >= $hard_cap) {
                $timed_out = 1;
                $timeout_error = sprintf(
                    'TIMEOUT (runtime >%ds; last output %ds ago)',
                    $hard_cap, $now - $last_output
                );
                $term_sent_at = $now;
                note_run_processes($pid, $pipe, \%run_descendants);

                # This is an absolute deadline, rather than a graceful
                # timeout: return control at --max-runtime even when CPAN
                # daemonized a worker and the original child has exited.
                terminate_process_group($pid, 'KILL');
                cleanup_run_processes(\%run_descendants);
                $kill_sent = 1;
                last;
            } elsif ($now >= $soft_deadline && ($now - $last_output) >= $activity_grace) {
                $timed_out = 1;
                $timeout_error = sprintf(
                    'TIMEOUT (soft limit %ds exceeded; no output for %ds)',
                    $secs, $now - $last_output
                );
                $term_sent_at = $now;
                note_run_processes($pid, $pipe, \%run_descendants);
                terminate_process_group($pid, 'TERM');
            }
        }

        if (($timed_out || $interrupted) && !$kill_sent
            && $term_sent_at && (time() - $term_sent_at) >= $KILL_AFTER) {
            note_run_processes($pid, $pipe, \%run_descendants);
            terminate_process_group($pid, 'KILL');
            cleanup_run_processes(\%run_descendants);
            $kill_sent = 1;
        }

        my @ready;
        if ($pipe_open) {
            @ready = $selector->can_read(1);
        } else {
            select(undef, undef, undef, 1);
        }
        for my $fh (@ready) {
            my $got = sysread $fh, my $chunk, 8192;
            if (!defined $got) {
                next if $!{EINTR};
                $selector->remove($fh);
                $pipe_open = 0;
                last;
            }
            if ($got == 0) {
                $selector->remove($fh);
                $pipe_open = 0;
                last;
            }
            write_log_chunk($log_fh, $chunk) if $log_fh;
            $output = append_bounded_output($output, $chunk);
            $last_output = time();
        }

        if (!$child_done) {
            my $reaped = waitpid($pid, WNOHANG);
            if ($reaped == $pid) {
                $child_done = 1;
            }
        }

        if (!$timed_out && !$interrupted && $progress_interval && time() >= $next_progress) {
            print_progress_line($start, $last_output, $secs);
            print "  Host process snapshot during target: ",
                host_process_capacity_snapshot(), "\n"
                if $take_process_snapshots;
            $next_progress += $progress_interval
                while $next_progress && $next_progress <= time();
        }

        # A detached child can retain the pipe after its direct parent exits.
        # Never let that pipe turn a timeout monitor into a permanent hang.
        if (($timed_out || $interrupted) && $kill_sent
            && $term_sent_at && (time() - $term_sent_at) >= ($KILL_AFTER + 5)) {
            last;
        }
    }

    if ($timed_out || $interrupted) {
        note_run_processes($pid, $pipe, \%run_descendants);
        cleanup_run_processes(\%run_descendants);
    }

    close $pipe;    # always close to avoid FD leak
    close $log_fh if $log_fh;
    waitpid($pid, WNOHANG) unless $child_done;

    die "Interrupted by SIGINT\n" if $interrupted;

    return ($output // '', $timed_out, $timeout_error);
}

sub append_bounded_output {
    my ($output, $chunk) = @_;
    $output .= $chunk;
    return $output if length($output) <= $MAX_CAPTURE_BYTES;
    return substr($output, -$MAX_CAPTURE_BYTES);
}

sub write_log_chunk {
    my ($fh, $chunk) = @_;
    my $offset = 0;
    my $length = length($chunk);

    while ($offset < $length) {
        my $written = syswrite($fh, $chunk, $length - $offset, $offset);
        if (!defined $written) {
            warn "log write failed: $!\n";
            last;
        }
        last if $written == 0;
        $offset += $written;
    }
}

sub terminate_process_group {
    my ($pid, $signal) = @_;
    if ($^O eq 'MSWin32') {
        kill $signal, $pid;
        return;
    }
    kill $signal, -$pid;
    kill $signal,  $pid;
}

# Build pid => ppid map from ps (one snapshot per call).
sub read_ppid_map {
    my %ppid;
    my $ps;
    my $ok;
    {
        local $SIG{__WARN__} = sub {
            warn @_ unless $_[0] =~ /^Can't exec "ps":/;
        };
        $ok = open $ps, '-|', 'ps', '-axo', 'pid=,ppid=';
    }
    return %ppid unless $ok;
    while (<$ps>) {
        my ($p, $pp) = split;
        next unless defined $p && defined $pp;
        $ppid{$p} = $pp;
    }
    close $ps;
    return %ppid;
}

# Record every descendant of $root (including $root) into $seen.
sub note_run_descendants {
    my ($root, $seen) = @_;
    return unless $root;

    my %ppid = read_ppid_map();
    my @frontier = ($root);
    $seen->{$root} = 1;

    while (@frontier) {
        my @next;
        for my $parent (@frontier) {
            for my $p (keys %ppid) {
                next unless ($ppid{$p} // -1) == $parent;
                next if $seen->{$p};
                $seen->{$p} = 1;
                push @next, $p;
            }
        }
        @frontier = @next;
    }
}

# CPAN.pm can fork a worker, have its original process exit, and let the
# worker create a new process group.  The worker is then reparented before a
# timeout-time PPID walk can see it, but it still holds the write end of our
# private output pipe.  Ask lsof for that exact pipe only at cleanup time;
# this cannot match an unrelated jperl process.
sub note_pipe_writer_pids {
    my ($pipe, $seen) = @_;
    return if $^O eq 'MSWin32';
    my $pipe_fd = fileno($pipe);
    return unless defined $pipe_fd;
    # open '-|' forks before evaluating its command arguments, so preserve
    # these in the monitor process rather than accidentally asking lsof about
    # its own PID/FDs.
    my $monitor_pid = $$;

    my $pipe_id;
    my $self_lsof;
    if (open $self_lsof, '-|', 'lsof', '-n', '-a', '-p', $monitor_pid, '-d', $pipe_fd) {
        while (<$self_lsof>) {
            if (/\bPIPE\s+(0x[0-9a-f]+)/i) {
                $pipe_id = $1;
                last;
            }
        }
        close $self_lsof;
    }
    return unless $pipe_id;

    my $lsof;
    return unless open $lsof, '-|', 'lsof', '-n';
    while (<$lsof>) {
        next unless /\bPIPE\b/ && /\Q$pipe_id\E/i;
        my ($writer_pid) = /^\S+\s+(\d+)\s+/;
        next unless $writer_pid && $writer_pid != $$;
        $seen->{$writer_pid} = 1;
    }
    close $lsof;
}

sub note_run_processes {
    my ($root, $pipe, $seen) = @_;
    note_run_descendants($root, $seen);
    note_pipe_writer_pids($pipe, $seen);
}

# Parallel prove workers and CPAN.pm's daemonized worker can land outside the
# original process group.  Every PID here was either a descendant observed
# from our forked child or a writer of its private output pipe, so it is safe
# to force-kill without touching unrelated user processes.
sub cleanup_run_processes {
    my ($descendants) = @_;
    for my $pid (sort { $a <=> $b } keys %$descendants) {
        next if $pid == $$;
        next unless kill 0, $pid;
        kill 9, $pid;
    }
}

sub print_progress_line {
    my ($start, $last_output, $soft_secs) = @_;
    my $now = time();
    my $extra = $now >= ($start + $soft_secs) ? ', past soft timeout' : '';
    printf "  ... still running (%s elapsed, %ds since output%s)\n",
        format_duration($now - $start), $now - $last_output, $extra;
}

sub format_duration {
    my ($seconds) = @_;
    $seconds = int($seconds);
    my $hours = int($seconds / 3600);
    my $mins  = int(($seconds % 3600) / 60);
    my $secs  = $seconds % 60;
    return sprintf('%dh%02dm%02ds', $hours, $mins, $secs) if $hours;
    return sprintf('%dm%02ds', $mins, $secs) if $mins;
    return sprintf('%ds', $secs);
}

sub log_path_for {
    my ($module) = @_;
    return File::Spec->catfile($target_log_dir, safe_log_name($module) . '.log');
}

sub output_file_contains {
    my ($path, $regex) = @_;
    return 0 unless defined $path && -f $path;
    open my $fh, '<', $path or return 0;
    while (my $line = <$fh>) {
        if ($line =~ $regex) {
            close $fh;
            return 1;
        }
    }
    close $fh;
    return 0;
}

sub classify_output_error_from_file {
    my ($path) = @_;
    return 'No parseable output' unless defined $path && -f $path;

    my %saw;
    if (open my $fh, '<', $path) {
        while (my $line = <$fh>) {
            $saw{too_many_registers} = 1 if $line =~ /Too many registers/;
            $saw{stack_overflow}     = 1 if $line =~ /StackOverflowError/;
            $saw{out_of_memory}      = 1 if $line =~ /OutOfMemoryError/;
            $saw{xs_unsupported}     = 1
                if $line =~ m{XS MODULE:|This module contains XS/C code\. PerlOnJava cannot compile native code\.|XS module not supported on PerlOnJava|Can't load loadable object for module|Can't locate ExtUtils/Constant\.pm in \@INC}i;
            $saw{syntax_error}       = 1 if $line =~ /Syntax error[^\n]*/i;
            $saw{missing_pm}       ||= $1 if $line =~ /Can't locate (\S+\.pm)/;
        }
        close $fh;
    }

    return 'PerlOnJava: register limit exceeded' if $saw{too_many_registers};
    return 'StackOverflowError'                  if $saw{stack_overflow};
    return 'OutOfMemoryError'                    if $saw{out_of_memory};
    return 'XS unsupported'                      if $saw{xs_unsupported};
    return "Missing: $saw{missing_pm}"           if $saw{missing_pm};
    return 'Syntax error'                        if $saw{syntax_error};
    return 'No parseable output';
}

sub classify_output_error {
    my ($output) = @_;
    return 'No parseable output' unless defined $output && length $output;
    return 'PerlOnJava: register limit exceeded' if $output =~ /Too many registers/;
    return 'StackOverflowError'                  if $output =~ /StackOverflowError/;
    return 'OutOfMemoryError'                    if $output =~ /OutOfMemoryError/;
    return 'XS unsupported'
        if $output =~ m{XS MODULE:|This module contains XS/C code\. PerlOnJava cannot compile native code\.|XS module not supported on PerlOnJava|Can't load loadable object for module|Can't locate ExtUtils/Constant\.pm in \@INC}im;
    return "Missing: $1"                         if $output =~ /Can't locate (\S+\.pm)/m;
    return 'Syntax error'                        if $output =~ /Syntax error[^\n]*/mi;
    return 'No parseable output';
}

# ──────────────────────────────────────────────────────────────────────
# Persistent .dat file I/O
# Format: module<TAB>status<TAB>tests<TAB>pass_count<TAB>error<TAB>date<TAB>reason<TAB>git_commit
# ──────────────────────────────────────────────────────────────────────
sub report_lock_name {
    my ($root) = @_;
    my $name = File::Spec->rel2abs($root);
    $name =~ s/[^A-Za-z0-9_.-]+/_/g;
    $name =~ s/^_+//;
    $name = substr($name, -140) if length($name) > 140;
    return "cpan-random-tester-$name.lock";
}

sub with_report_lock {
    my ($code) = @_;
    open my $lock_fh, '>>', $report_lock
        or die "Cannot open report lock $report_lock: $!\n";
    flock($lock_fh, LOCK_EX)
        or die "Cannot lock report state $report_lock: $!\n";

    my $ok = eval {
        $code->();
        1;
    };
    my $err = $@;

    flock($lock_fh, LOCK_UN);
    close $lock_fh;

    die $err unless $ok;
}

sub reload_report_state {
    %pass_modules = load_dat($pass_dat);
    %fail_modules = load_dat($fail_dat);
    %skip_modules = load_dat($skip_dat);
    %perl_fail_modules = load_dat($perl_fail_dat);
    %perl_timeout_modules = load_dat($perl_timeout_dat);
}

sub save_report_state {
    save_dat($pass_dat, \%pass_modules);
    save_dat($fail_dat, \%fail_modules);
    save_dat($skip_dat, \%skip_modules);
    save_dat($perl_fail_dat, \%perl_fail_modules);
    save_dat($perl_timeout_dat, \%perl_timeout_modules);
    generate_report();
}

sub finalize_report_state {
    with_report_lock(sub {
        reload_report_state();
        if ($count_option_supplied) {
            my $removed = trim_report_state($count);
            if ($removed) {
                save_report_state();
                print "Removed $removed oldest report entries; Modules Tested is capped at $count.\n";
            } else {
                generate_report();
            }
        } else {
            generate_report();
        }
    });
}

sub trim_report_state {
    my ($limit) = @_;
    my %entries_by_date;
    my $entry_count = 0;
    my @categories = (
        [PASS      => \%pass_modules],
        [FAIL      => \%fail_modules],
        [SKIP      => \%skip_modules],
        [PERL_FAIL => \%perl_fail_modules],
        [PERL_TIMEOUT => \%perl_timeout_modules],
    );

    for my $category (@categories) {
        my ($status, $modules) = @$category;
        for my $module (keys %$modules) {
            my $date = $modules->{$module}{date} // '';
            push @{$entries_by_date{$date}}, [$modules, $module];
            $entry_count++;
        }
    }

    my $excess = $entry_count - $limit;
    return 0 unless $excess > 0;

    my $removed = 0;
    for my $date (sort keys %entries_by_date) {
        my @dated_entries = @{$entries_by_date{$date}};
        my $remove_count = @dated_entries < $excess ? @dated_entries : $excess;

        # Only the boundary date needs random selection. If all entries from
        # this date are older than the boundary, remove them without shuffling.
        for my $i (0 .. $remove_count - 1) {
            my $j = $i + int(rand(@dated_entries - $i));
            @dated_entries[$i, $j] = @dated_entries[$j, $i];
            my ($modules, $module) = @{$dated_entries[$i]};
            delete $modules->{$module};
        }

        $removed += $remove_count;
        $excess -= $remove_count;
        last unless $excess;
    }

    return $removed;
}

sub persist_module_results {
    my ($results, $record_pass_regressions, $target_module, $source_log_path) = @_;
    my %changes = (
        new_pass  => 0,
        new_fail  => 0,
        new_skip  => 0,
        new_perl_fail => 0,
        new_perl_timeout => 0,
        upgraded  => 0,
        regressed => 0,
    );
    my @events;
    my @diagnostics;

    with_report_lock(sub {
        reload_report_state();
        # reload_report_state() re-reads the on-disk keys inside the lock, so
        # apply the same archive-alias migration before comparing outcomes.
        for my $records (\%pass_modules, \%fail_modules, \%skip_modules, \%perl_fail_modules, \%perl_timeout_modules) {
            normalize_report_module_aliases($records, \%module_to_dist, \%dist_to_canonical_module);
        }

        for my $raw (@$results) {
            my $mod = $raw->{module};
            next unless $mod;

            my $r = { %$raw };
            $r->{date} = strftime('%Y-%m-%d', localtime);

            if (($r->{status} // '') eq 'PASS') {
                $r->{git_commit} = $git_commit;
                delete $skip_modules{$mod};
                delete $perl_fail_modules{$mod};
                delete $perl_timeout_modules{$mod};

                if ($fail_modules{$mod}) {
                    delete $fail_modules{$mod};
                    $changes{upgraded}++;
                    my $line = sprintf "  ^ UPGRADE %-38s FAIL -> PASS", $mod;
                    $line .= sprintf " (%s subtests)", $r->{tests} if $r->{tests};
                    push @events, $line;
                } elsif ($pass_modules{$mod}) {
                    $pass_modules{$mod} = $r;
                    next;
                } else {
                    $changes{new_pass}++;
                    my $line = sprintf "  + PASS    %-38s", $mod;
                    $line .= sprintf " (%s subtests)", $r->{tests} if $r->{tests};
                    push @events, $line;
                }
                $pass_modules{$mod} = $r;

            } elsif (($r->{status} // '') eq 'SKIP') {
                delete $pass_modules{$mod};
                delete $fail_modules{$mod};
                delete $perl_fail_modules{$mod};
                delete $perl_timeout_modules{$mod};
                if ($skip_modules{$mod}) {
                    $skip_modules{$mod} = $r;
                    next;
                }
                $skip_modules{$mod} = $r;
                $changes{new_skip}++;
                push @events, sprintf "  - SKIP    %-38s (%s)", $mod, $r->{reason} // '';

            } elsif (($r->{status} // '') eq 'PERL_FAIL') {
                delete $pass_modules{$mod};
                delete $fail_modules{$mod};
                delete $skip_modules{$mod};
                delete $perl_timeout_modules{$mod};
                if ($perl_fail_modules{$mod}) {
                    $perl_fail_modules{$mod} = $r;
                    next;
                }
                $perl_fail_modules{$mod} = $r;
                $changes{new_perl_fail}++;
                push @events, sprintf "  - PERL FAIL %-33s (standard Perl failed)", $mod;

            } elsif (($r->{status} // '') eq 'PERL_TIMEOUT') {
                delete $pass_modules{$mod};
                delete $fail_modules{$mod};
                delete $skip_modules{$mod};
                delete $perl_fail_modules{$mod};
                if ($perl_timeout_modules{$mod}) {
                    $perl_timeout_modules{$mod} = $r;
                    next;
                }
                $perl_timeout_modules{$mod} = $r;
                $changes{new_perl_timeout}++;
                push @events, sprintf "  - PERL TIMEOUT %-30s (standard Perl timed out)", $mod;
                push @diagnostics, {
                    kind => 'PERL_TIMEOUT', result => $r,
                    target_module => $target_module, source_log => $source_log_path,
                };

            } else {
                delete $skip_modules{$mod};
                delete $perl_fail_modules{$mod};
                delete $perl_timeout_modules{$mod};

                # Default runs can observe transient dependency failures while
                # testing another target, so keep known PASS entries stable there.
                # Explicit module/retest-age runs are intentional re-tests and
                # should record regressions.
                if ($pass_modules{$mod}) {
                    next unless $record_pass_regressions;

                    my $previous_pass = { %{$pass_modules{$mod}} };
                    delete $pass_modules{$mod};
                    $fail_modules{$mod} = $r;
                    $changes{regressed}++;
                    push @events, fail_event_line('  ! REGRESS', $mod, $r, 'PASS -> FAIL');
                    push @diagnostics, {
                        kind => 'REGRESS', result => $r,
                        previous_pass => $previous_pass,
                        target_module => $target_module, source_log => $source_log_path,
                    };
                    next;
                }

                if ($fail_modules{$mod}) {
                    $fail_modules{$mod} = $r;
                    push @events, sprintf "  - FAIL    %-38s [%s]", $mod, categorize_error($r);
                    push @diagnostics, {
                        kind => 'FAIL', result => $r,
                        target_module => $target_module, source_log => $source_log_path,
                    };
                    next;
                }

                $changes{new_fail}++;
                $fail_modules{$mod} = $r;
                push @events, fail_event_line('  - FAIL   ', $mod, $r, undef);
                push @diagnostics, {
                    kind => 'FAIL', result => $r,
                    target_module => $target_module, source_log => $source_log_path,
                };
            }
        }

        # Add the target and dependency results, then keep the window capped.
        trim_report_state($count) if $sliding_window;
        save_report_state();
    });

    return (\%changes, \@events, \@diagnostics);
}

# The compatibility report intentionally records only current state.  These
# out-of-tree files preserve the raw jcpan output and, for regressions, the
# PASS record that was replaced by the new failure.
sub archive_failure_diagnostics {
    my ($diagnostics) = @_;
    my @archived;

    for my $event (@$diagnostics) {
        my $result = $event->{result} || {};
        my $kind = $event->{kind} || 'FAIL';
        my $archive_dir = $kind eq 'REGRESS' ? $regression_log_dir : $failure_log_dir;
        my $name = join '--from--', safe_log_name($result->{module}),
            safe_log_name($event->{target_module});
        my $archive_path = unique_archive_path(
            File::Spec->catfile($archive_dir, "$name.log"),
        );

        if (defined $event->{source_log} && -f $event->{source_log}) {
            copy($event->{source_log}, $archive_path)
                or warn "Cannot archive diagnostic log '$archive_path': $!\n";
        } else {
            warn "No source log available for $kind $result->{module}\n";
        }

        my $index_path = File::Spec->catfile(
            $log_dir, $kind eq 'REGRESS' ? 'REGRESSIONS.tsv' : 'FAILURES.tsv',
        );
        append_diagnostic_index($index_path, $event, $archive_path);
        push @archived, $archive_path;
    }

    return @archived;
}

sub safe_log_name {
    my ($name) = @_;
    $name //= 'unknown';
    $name =~ s/::/-/g;
    $name =~ s/[^A-Za-z0-9_.-]/_/g;
    return $name;
}

sub unique_archive_path {
    my ($path) = @_;
    return $path unless -e $path;

    my ($base, $dir, $suffix) = fileparse($path, qr/\.log/);
    my $i = 2;
    my $candidate;
    do {
        $candidate = File::Spec->catfile($dir, "$base-$i$suffix");
        $i++;
    } while (-e $candidate);
    return $candidate;
}

sub append_diagnostic_index {
    my ($path, $event, $archive_path) = @_;
    my $new_file = !-e $path || !-s $path;
    open my $fh, '>>', $path or do {
        warn "Cannot write diagnostic index '$path': $!\n";
        return;
    };
    print $fh join("\t", qw(timestamp kind module target_module log_path pass_count test_count error previous_pass_date previous_pass_commit)), "\n"
        if $new_file;

    my $r = $event->{result} || {};
    my $previous = $event->{previous_pass} || {};
    print $fh join("\t", map { diagnostic_field($_) }
        strftime('%Y-%m-%d %H:%M:%S', localtime),
        $event->{kind}, $r->{module}, $event->{target_module}, $archive_path,
        $r->{pass_count}, $r->{tests}, $r->{error},
        $previous->{date}, $previous->{git_commit},
    ), "\n";
    close $fh;
}

sub diagnostic_field {
    my ($value) = @_;
    $value //= '';
    $value =~ s/[\t\r\n]+/ /g;
    return $value;
}

sub fail_event_line {
    my ($prefix, $mod, $r, $transition) = @_;
    my $line = sprintf "%s %-38s", $prefix, $mod;
    $line .= " $transition" if defined $transition;
    if (my $counts = result_count_label($r)) {
        $line .= " ($counts)";
    }
    if ($r->{error}) {
        my $err = $r->{error};
        $err = substr($err, 0, 45) . '...' if length($err) > 48;
        $line .= " [$err]";
    }
    return $line;
}

sub should_skip_selected_module {
    my ($module) = @_;
    return (0, '') if $modules_arg ne '';
    return (0, '') if $sliding_window;

    my $reason = '';
    with_report_lock(sub {
        reload_report_state();
        if ($retest_age > 0) {
            for my $records (\%pass_modules, \%fail_modules, \%skip_modules, \%perl_fail_modules, \%perl_timeout_modules) {
                normalize_report_module_aliases($records, \%module_to_dist, \%dist_to_canonical_module);
            }
        }

        if ($retest_age > 0) {
            if (my $r = $skip_modules{$module}) {
                $reason = 'already skipped by another instance';
                return;
            }

            my $record = $pass_modules{$module} || $fail_modules{$module};
            return unless $record;
            my $date = $record->{date} // '';
            return if !$date || $date le cutoff_date_for_days_ago($retest_age);

            $reason = "already tested on $date by another instance";
            return;
        }

        if ($pass_modules{$module}) {
            $reason = 'already marked PASS by another instance';
        } elsif ($skip_modules{$module}) {
            $reason = 'already marked SKIP by another instance';
        }
    });

    return ($reason ne '' ? 1 : 0, $reason);
}

sub write_file_atomic {
    my ($file, $writer) = @_;
    my ($volume, $dir, $base) = File::Spec->splitpath($file);
    my $tmp = File::Spec->catpath(
        $volume,
        $dir,
        ".$base.$$." . time() . "." . int(rand(1_000_000)) . ".tmp"
    );

    open my $fh, '>', $tmp or die "Cannot write $tmp: $!\n";
    my $ok = eval {
        $writer->($fh);
        close $fh or die "Cannot close $tmp: $!\n";
        1;
    };
    my $err = $@;

    if (!$ok) {
        close $fh if fileno($fh);
        unlink $tmp;
        die $err;
    }

    rename $tmp, $file or do {
        my $rename_error = $!;
        unlink $tmp;
        die "Cannot replace $file with $tmp: $rename_error\n";
    };
}

sub load_dat {
    my ($file) = @_;
    my %data;
    return %data unless -f $file;
    open my $fh, '<', $file or return %data;
    while (<$fh>) {
        chomp;
        my ($mod, $status, $tests, $pass, $error, $date, $reason, $commit)
            = split /\t/, $_, 8;
        next unless $mod;
        $data{$mod} = {
            module     => $mod,
            status     => $status // 'UNKNOWN',
            tests      => (defined $tests  && $tests  ne '') ? $tests  : undef,
            pass_count => (defined $pass   && $pass   ne '') ? $pass   : undef,
            error      => $error  // '',
            date       => $date   // '',
            reason     => $reason // '',
            git_commit => $commit // '',
        };
    }
    close $fh;
    return %data;
}

sub save_dat {
    my ($file, $data) = @_;
    write_file_atomic($file, sub {
        my ($fh) = @_;
        for my $mod (sort keys %$data) {
            my $r = $data->{$mod};
            printf $fh "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n",
                $mod,
                $r->{status}     // '',
                $r->{tests}      // '',
                $r->{pass_count} // '',
                $r->{error}      // '',
                $r->{date}       // '',
                $r->{reason}     // '',
                $r->{git_commit} // '';
        }
    });
}

# ──────────────────────────────────────────────────────────────────────
# Markdown report generator
# ──────────────────────────────────────────────────────────────────────
sub generate_report {
    my $now = strftime('%Y-%m-%d %H:%M:%S', localtime);
    my $total_pass = scalar keys %pass_modules;
    my $total_fail = scalar keys %fail_modules;
    my $total_skip = scalar keys %skip_modules;
    my $total_perl_fail = scalar keys %perl_fail_modules;
    my $total_perl_timeout = scalar keys %perl_timeout_modules;
    my $total_sampled = $total_pass + $total_fail + $total_skip + $total_perl_fail + $total_perl_timeout;
    my $total_tested = $total_pass + $total_fail;
    my $pass_pct = pass_percentage($total_pass, $total_fail);
    my %fail_by_category = failure_category_counts(\%fail_modules);

    write_file_atomic($report_md, sub {
        my ($fh) = @_;

        print $fh <<HEADER;
# CPAN Module Compatibility Report for PerlOnJava

> Auto-generated by `dev/tools/cpan_random_tester.pl` on $now
>
> Modules are randomly selected from the full CPAN index and tested
> with `./jcpan -t`. Dependencies are tested too; every module that
> appears in the output is recorded.

## Summary

| Metric | Count |
|--------|-------|
| **Total modules sampled** | $total_sampled |
| **Modules Tested** | $total_tested |
| **Pass** | $total_pass ($pass_pct%) |
| **Fail** | $total_fail |
| &nbsp;&nbsp;Some tests fail | $fail_by_category{'Some tests fail'} |
| &nbsp;&nbsp;Time out | $fail_by_category{'Time out'} |
| &nbsp;&nbsp;XS unsupported | $fail_by_category{'XS unsupported'} |
| &nbsp;&nbsp;Dependency fail | $fail_by_category{'Dependency fail'} |
| &nbsp;&nbsp;Other failures | $fail_by_category{'Fail'} |
HEADER

        print $fh <<SKIPPED_SUMMARY;

| Skipped metric | Count |
|----------------|-------|
| **Skipped** | $total_skip |
| **Skipped because Perl failed** | $total_perl_fail |
| **Standard Perl timed out** | $total_perl_timeout |

SKIPPED_SUMMARY

        # ── Pass list ──
        print $fh "## Modules That Pass All Tests\n\n";
        if ($total_pass > 0) {
            print $fh "| Module | Subtests | Date | Git Commit |\n";
            print $fh "|--------|----------|------|------------|\n";
            for my $mod (sort keys %pass_modules) {
                my $r = $pass_modules{$mod};
                my $tests  = defined $r->{tests} ? $r->{tests} : '-';
                my $date   = $r->{date}       // '';
                my $commit = $r->{git_commit} // '';
                print $fh "| $mod | $tests | $date | $commit |\n";
            }
        } else {
            print $fh "_No modules have passed yet._\n";
        }
        print $fh "\n";

        # ── Fail list grouped by error type ──
        print $fh "## Modules That Fail Tests\n\n";
        if ($total_fail > 0) {
            my %by_error;
            for my $mod (sort keys %fail_modules) {
                my $r = $fail_modules{$mod};
                my $cat = categorize_error($r);
                push @{$by_error{$cat}}, $r;
            }

            for my $cat (sort keys %by_error) {
                my @mods = @{$by_error{$cat}};
                printf $fh "### %s (%d modules)\n\n", $cat, scalar @mods;
                print $fh "| Module | Pass/Total | Error | Date |\n";
                print $fh "|--------|-----------|-------|------|\n";
                for my $r (sort { $a->{module} cmp $b->{module} } @mods) {
                    my $tests = result_count_label($r) // '';
                    my $error = $r->{error} // '';
                    $error =~ s/\|/\\|/g;
                    my $date = $r->{date} // '';
                    print $fh "| $r->{module} | $tests | $error | $date |\n";
                }
                print $fh "\n";
            }
        } else {
            print $fh "_No failures recorded yet._\n";
        }

        # ── Skip list ──
        if ($total_skip > 0) {
            print $fh "## Skipped Modules\n\n";
            print $fh "These modules were recognized as intentionally skipped by the tester.\n\n";
            print $fh "| Module | Reason | Date |\n";
            print $fh "|--------|--------|------|\n";
            for my $mod (sort keys %skip_modules) {
                my $r = $skip_modules{$mod};
                print $fh "| $mod | $r->{reason} | $r->{date} |\n";
            }
            print $fh "\n";
        }

        if ($total_perl_fail > 0) {
            print $fh "## Skipped Because Standard Perl Failed\n\n";
            print $fh "These PerlOnJava failures were reproduced by the isolated standard-Perl oracle.\n\n";
            print $fh "| Module | Date |\n";
            print $fh "|--------|------|\n";
            for my $mod (sort keys %perl_fail_modules) {
                my $r = $perl_fail_modules{$mod};
                print $fh "| $mod | $r->{date} |\n";
            }
            print $fh "\n";
        }

        if ($total_perl_timeout > 0) {
            print $fh "## Standard Perl Timed Out\n\n";
            print $fh "The standard Perl oracle did not finish, so these PerlOnJava failures have no completed baseline comparison.\n\n";
            print $fh "| Module | Date | Reason |\n|--------|------|--------|\n";
            for my $mod (sort keys %perl_timeout_modules) {
                my $r = $perl_timeout_modules{$mod};
                my $reason = $r->{reason} // '';
                $reason =~ s/\|/\\|/g;
                print $fh "| $mod | $r->{date} | $reason |\n";
            }
            print $fh "\n";
        }

        print $fh <<FOOTER;
## How to Reproduce

```bash
# Test 10 random modules (default — uses jcpan -t)
perl dev/tools/cpan_random_tester.pl

# Test more modules
perl dev/tools/cpan_random_tester.pl --count 50

# Run CPAN test files in parallel inside each module
perl dev/tools/cpan_random_tester.pl --jobs 8 --count 20

# Install mode (deps stay installed for future runs)
perl dev/tools/cpan_random_tester.pl --install --count 20

# Regenerate this report from existing data
perl dev/tools/cpan_random_tester.pl --report-only

# Reproducible random seed
perl dev/tools/cpan_random_tester.pl --seed 42 --count 20
```

## Data Files

- `dev/cpan-reports/cpan-compatibility-pass.dat` — Pass list (TSV, includes git commit)
- `dev/cpan-reports/cpan-compatibility-fail.dat` — Fail list (TSV)
- `dev/cpan-reports/cpan-compatibility-skip.dat` — Skip list (TSV)
- `dev/cpan-reports/cpan-compatibility-perl-fail.dat` — Failures reproduced by standard Perl (TSV)
- `dev/cpan-reports/cpan-compatibility-perl-timeout.dat` — Standard-Perl oracle timeouts (TSV)
- `/tmp/cpan_random_logs/<Run-ID>/targets/` — Raw output for each selected target
- `/tmp/cpan_random_logs/<Run-ID>/failures/` and `FAILURES.tsv` — Saved FAIL output and index
- `/tmp/cpan_random_logs/<Run-ID>/regressions/` and `REGRESSIONS.tsv` — PASS→FAIL output,
  including the replaced PASS date and commit for later bisecting
FOOTER
    });
}

sub categorize_error {
    my ($r) = @_;
    my $err = $r->{error} // '';

    return 'Time out'         if $err =~ /TIMEOUT/i;
    return 'XS unsupported'   if $err =~ /XS unsupported|XS module not supported on PerlOnJava|Can't load loadable object for module/i;
    return 'Dependency fail'  if $err =~ /one dependency not OK|Dependency fail/i;
    return 'Some tests fail'  if $err =~ /subtests failed|test programs failed/i
                              || (defined $r->{tests} && $r->{tests} > 0);
    return 'Fail';
}

sub failure_marker_from_log_line {
    my ($line, $current_module) = @_;

    return ('XS unsupported', $1) if $line =~ /XS MODULE:\s*(\S+)/;
    # The named loadable object can be a dependency. Attribute the failure to
    # the distribution currently being configured or tested, which is the
    # result row that must be categorized (the dependency may have no row).
    return ('XS unsupported', $current_module)
        if $current_module
            && $line =~ /Can't load loadable object for module\s+\S+?(?::|\s|$)/i;
    return ('XS unsupported', $current_module)
        if $current_module
            && $line =~ /This module contains XS\/C code\. PerlOnJava cannot compile native code\./i;
    return ('XS unsupported', $current_module)
        if $current_module
            && $line =~ m{Can't locate ExtUtils/Constant\.pm in \@INC};
    return ('Dependency fail', $current_module, $1)
        if $current_module && $line =~ /one dependency not OK\s*\(([^)]+)\)/i;
    return ('Dependency fail', $current_module, $1)
        if $current_module && $line =~ /\d+\s+dependencies missing\s*\(([^)]+)\)/i;
    return;
}

sub apply_failure_markers_to_results {
    my ($results, $xs_unsupported, $dependency_failures) = @_;
    for my $r (@$results) {
        next unless ($r->{status} // '') eq 'FAIL';
        my $module = $r->{module} // '';
        if (exists $dependency_failures->{$module}) {
            $r->{error} = 'Dependency fail: ' . $dependency_failures->{$module};
        } elsif ($xs_unsupported->{$module}) {
            $r->{error} = 'XS unsupported';
        }
    }
}

sub failure_category_counts {
    my ($failures) = @_;
    my %counts = map { $_ => 0 }
        ('Some tests fail', 'Time out', 'XS unsupported', 'Dependency fail', 'Fail');
    $counts{categorize_error($_)}++ for values %$failures;
    return %counts;
}

sub pass_percentage {
    my ($pass, $fail) = @_;
    return '0.0' unless ($pass + $fail) > 0;
    return sprintf('%.1f', $pass / ($pass + $fail) * 100);
}

sub cutoff_date_for_days_ago {
    my ($days_ago) = @_;
    my $cutoff_seconds = time() - ($days_ago * 86400);
    return strftime('%Y-%m-%d', localtime($cutoff_seconds));
}

sub print_usage {
    print <<'USAGE';
cpan_random_tester.pl - Random CPAN Module Tester for PerlOnJava

Usage:
  perl dev/tools/cpan_random_tester.pl [options]

Options:
  --count N, -n N  Number of random target modules to test (default: 10)
                   Dependencies are tested too, so actual module count is higher.
                   When explicitly supplied without --retest-age or --modules,
                   samples all targets and keeps a rolling window of N results.
  --modules LIST   Test specific modules instead of random selection.
                   Can be:
                     - Comma-separated: --modules Foo::Bar,Baz::Qux
                     - File path: --modules modules.txt (one per line, # for comments)
  --timeout N      Default timeout per target module in seconds (default: 2400).
                   This is a soft wall clock: after this time, runs continue
                   while they keep producing output.
                   Known-slow distributions use a larger timeout wired in this script.
  --activity-grace N
                   After --timeout has elapsed, kill the target if it produces
                   no output for this many seconds (default: 600).
  --max-runtime N  Hard cap per target module in seconds (default: 5400,
                   90 minutes). Stops chatty installs/tests that never finish.
                   Pass 0 to disable the hard cap.
  --progress-interval N
                   Print a progress heartbeat every N seconds while a target is
                   still running (default: 60; 0 disables).
  --jobs N         Pass `--jobs N` to jcpan so CPAN test files run in parallel
                   inside each target module (default: 1).
  --install        Use jcpan (install) instead of jcpan -t (test only).
                   Deps stay installed for future runs, but already-installed
                   modules are skipped (no re-test).
  --retest-age N   Include modules tested N or more days ago (re-randomizes pick).
                   Useful for detecting regressions or improvements over time.
  --perl-oracle MODE
                   Standard-Perl confirmation for PerlOnJava failures:
                   `failures` (default) or `never`.
  --perl-oracle-timeout N
                   Hard timeout in seconds for each standard-Perl check
                   (default: 600), additionally bounded by --max-runtime
                   when that cap is enabled.
  --strict-exit    Exit non-zero unless every explicitly selected target
                   distribution reaches PASS. Dependencies may still fail
                   independently and are recorded in the report.
  --report-only    Regenerate .md report from existing .dat files
  --seed N         Random seed for reproducible module selection
  --help           Show this help

Behavior:
  - Default: uses jcpan -t (always runs tests, even for installed modules).
  - With no explicit -n or --retest-age, targets are chosen from modules that
    haven't passed yet. With explicit -n alone, targets are sampled from the
    full CPAN index, including previously tested modules.
  - --retest-age keeps its age-based selection behavior. --modules selects only
    the requested targets.
  - Dependencies discovered during a run are recorded too (PASS/FAIL).
  - A few heavy targets (e.g. DBIx::Class and Excel::Writer::XLSX) have a higher per-module timeout in the script.
    Their effective hard cap is also extended to include the configured idle
    grace period, so a smaller global --max-runtime does not cancel the exception.
  - Long targets are not killed merely for crossing --timeout if their output
    is still active; they time out after --activity-grace seconds without
    output, or unconditionally at --max-runtime (default 90 minutes).
  - On timeout, stray perlonjava JVMs that are still descendants of the
    forked jcpan child are cleaned up; unrelated user jperl runs are left alone.
  - --jobs parallelizes test files within a single jcpan run. This script keeps
    target modules sequential to avoid CPAN build/install directory contention.
  - If a previously-failed module now passes (e.g., its deps got
    installed), the record is upgraded from FAIL to PASS.
  - PASS results include the git commit hash for regression bisecting.
  - --strict-exit is intended for release gates and checks selected targets,
    not every dependency discovered during their runs.
  - By default, PerlOnJava failures are re-tested with system Perl in an
    isolated CPAN home. Failures reproduced there are listed separately as
    "Skipped because Perl failed". Oracle timeouts are listed separately as
    "Standard Perl timed out" because they provide no baseline verdict.
  - Results accumulate across runs (never discarded).
  - Explicit --count/-n caps report entries at that count. In sliding-window
    mode, each target and its dependency results are recorded before the oldest
    entries are expired; equal-date entries are expired randomly.
  - Multiple instances can run concurrently. Report updates are protected
    by a lock, reload the latest shared state before each write, and replace
    files atomically so results from parallel runs are not lost.
  - Default runs re-check each selected target before starting it and skip
    targets another instance has already marked PASS or SKIP.

Examples:
  perl dev/tools/cpan_random_tester.pl                   # 10 targets
  perl dev/tools/cpan_random_tester.pl --count 50        # rolling window of 50
  perl dev/tools/cpan_random_tester.pl --modules Foo::Bar,Baz::Qux  # Specific modules
  perl dev/tools/cpan_random_tester.pl --modules list.txt # From file
  perl dev/tools/cpan_random_tester.pl --jobs 8 -n 20      # window of 20 results
  perl dev/tools/cpan_random_tester.pl --activity-grace 600 -n 20  # tolerate quiet phases
  perl dev/tools/cpan_random_tester.pl --seed 42 -n 20   # reproducible
  perl dev/tools/cpan_random_tester.pl --report-only     # regen report
  perl dev/tools/cpan_random_tester.pl --retest-age 7 -n 30  # test modules not tested in 7 days
  perl dev/tools/cpan_random_tester.pl --perl-oracle never  # disable standard-Perl checks

Output:
  dev/cpan-reports/cpan-compatibility.md         Markdown report
  dev/cpan-reports/cpan-compatibility-pass.dat   Pass list (TSV)
  dev/cpan-reports/cpan-compatibility-fail.dat   Fail list (TSV)
  dev/cpan-reports/cpan-compatibility-skip.dat   Skip list (TSV)
  dev/cpan-reports/cpan-compatibility-perl-fail.dat  Standard-Perl failures (TSV)
  dev/cpan-reports/cpan-compatibility-perl-timeout.dat  Standard-Perl oracle timeouts (TSV)
  /tmp/cpan_random_logs/<Run-ID>/           Per-module logs
  .agents/skills/classify-cpan-failures/    Triage guidance for FAIL/REGRESS logs

Concurrent Execution:
  Yes, multiple instances can run simultaneously. They will:
  - Independently randomize which modules to test
  - Lock, reload, merge, and atomically rewrite the shared report files
  - Re-check random/default targets before starting to reduce duplicate work
  - Write logs under separate run-specific directories

USAGE
}
