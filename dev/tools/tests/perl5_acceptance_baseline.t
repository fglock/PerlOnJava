use strict;
use warnings;

use File::Spec;
use File::Temp qw(tempdir);
use FindBin;
use Test::More tests => 12;

my $root = File::Spec->rel2abs(
    File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
my $tool = File::Spec->catfile($root, 'dev', 'tools',
    'perl5_acceptance_baseline.pl');
my $comparator = File::Spec->catfile($root, 'dev', 'tools',
    'compare_test_results.pl');
my $temporary = tempdir(CLEANUP => 1);

sub write_file {
    my ($name, $content) = @_;
    my $path = File::Spec->catfile($temporary, $name);
    open my $fh, '>:raw', $path or die "Cannot write $path: $!";
    print {$fh} $content;
    close $fh;
    return $path;
}

sub read_file {
    my ($path) = @_;
    open my $fh, '<:raw', $path or die "Cannot read $path: $!";
    local $/;
    return scalar <$fh>;
}

sub run_log {
    my (%option) = @_;
    my @rows = @{$option{rows}};
    my $log = "Finding test files in perl5_t/t...\n"
        . 'Found ' . ($option{found} // scalar @rows) . " test files\n";
    my $index = 0;
    $log .= sprintf("[%3d/%d] %-40s ... %s %d/%d ok (%.2fs)\n",
        ++$index, scalar @rows, @$_) for @rows;
    $log .= "\nTEST SUMMARY:\n  Total files: " . @rows . "\n"
        unless $option{unfinished};
    return $log;
}

sub run_tool {
    my (@arguments) = @_;
    my $output = qx{"$^X" "$tool" @arguments 2>&1};
    return ($? >> 8, $output);
}

my @rows = (
    ['perl5_t/t/op/b.t', "\xE2\x9C\x93", 5, 5, 1.25],
    ['perl5_t/t/op/a.t', "\xE2\x9C\x97", 3, 4, 0.50],
    ['perl5_t/t/bigmem/z.t', "\xE2\x9C\x93", 0, 0, 2.00],
);
my $log = write_file('run.log', run_log(rows => \@rows));
my $baseline = File::Spec->catfile($temporary, 'baseline.txt');

my ($status, $output) = run_tool('--output', qq{"$baseline"},
    '--perl5-commit', 'abc123', '--runner-options', '"--jobs 5"',
    qq{"$log"});
is($status, 0, 'a complete run is accepted') or diag $output;
my $content = read_file($baseline);
like($content, qr/^# perl5-commit: abc123$/m, 'perl5 commit is recorded');
like($content, qr/^# runner-options: --jobs 5$/m, 'runner options are recorded');
unlike($content, qr/\d+\.\d+s\)/, 'timings are dropped');
my @paths = $content =~ m{^\[\s*\d+/3\] (\S+) }mg;
is_deeply(\@paths,
    ['perl5_t/t/bigmem/z.t', 'perl5_t/t/op/a.t', 'perl5_t/t/op/b.t'],
    'rows are sorted by path and renumbered');

# The same run in a different completion order with different timings must
# produce an identical baseline, so that a refresh diff shows only count changes.
my @reordered = map { [@{$_}[0 .. 3], 9.99] } reverse @rows;
my $log2 = write_file('run2.log', run_log(rows => \@reordered));
my $baseline2 = File::Spec->catfile($temporary, 'baseline2.txt');
run_tool('--output', qq{"$baseline2"}, '--perl5-commit', 'abc123',
    '--runner-options', '"--jobs 5"', qq{"$log2"});
is(read_file($baseline2), $content,
    'completion order and timings do not change the baseline');

my $report = qx{"$^X" "$comparator" --fail-on-regression --fail-on-new-invalid "$baseline" "$log" 2>&1};
is($? >> 8, 0, 'the comparator reads the baseline and accepts the same run')
    or diag $report;

my @regressed = map { [@$_] } @rows;
$regressed[0][2] = 4;
my $log3 = write_file('run3.log', run_log(rows => \@regressed));
$report = qx{"$^X" "$comparator" --fail-on-regression --fail-on-new-invalid "$baseline" "$log3" 2>&1};
is($? >> 8, 1, 'the comparator rejects a run that loses a passing test');

my $timeout_log = write_file('timeout.log', run_log(rows => [
    @rows, ['perl5_t/t/op/slow.t', 'T', 1, 9, 600.00],
]));
my $rejected = File::Spec->catfile($temporary, 'rejected.txt');
($status, $output) = run_tool('--output', qq{"$rejected"}, qq{"$timeout_log"});
isnt($status, 0, 'a run with a timeout row is rejected');
like($output, qr{perl5_t/t/op/slow\.t \(T\)}, 'the rejected row is named');

my $unfinished = write_file('unfinished.log',
    run_log(rows => \@rows, unfinished => 1));
($status, $output) = run_tool('--output', qq{"$rejected"}, qq{"$unfinished"});
isnt($status, 0, 'an unfinished run is rejected');

my $short = write_file('short.log', run_log(rows => \@rows, found => 4));
($status, $output) = run_tool('--output', qq{"$rejected"}, qq{"$short"});
ok($status != 0 && !-e $rejected,
    'a run missing result rows is rejected and writes nothing');
