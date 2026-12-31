use strict;
use warnings;

use File::Spec;
use FindBin;
use POSIX qw(strftime);
use Test::More;

my $tool = File::Spec->rel2abs(File::Spec->catfile(
    $FindBin::Bin, '..', 'cpan_random_tester.pl',
));
open my $fh, '<', $tool or die "cannot read $tool: $!";
my $source = do { local $/; <$fh> };
close $fh or die "cannot close $tool: $!";

our (%pass_modules, %fail_modules, %skip_modules, %perl_fail_modules,
    %perl_timeout_modules, %module_to_dist, %dist_to_canonical_module, $git_commit,
    $count, $sliding_window);
my $module = 'Example::Native';
my %saved;
sub with_report_lock { $_[0]->() }
sub reload_report_state {
    $fail_modules{$module} = { status => 'FAIL', error => 'No parseable output' };
}
sub normalize_report_module_aliases {}
sub save_report_state { %saved = %fail_modules }

for my $pattern (
    qr/(sub persist_module_results \{.*?)(?=\n# The compatibility report)/s,
    qr/(sub categorize_error \{.*?)(?=\nsub failure_marker_from_log_line)/s,
) {
    my ($section) = $source =~ $pattern;
    die 'cannot find CPAN tester helper' unless defined $section;
    eval $section;
    die $@ if $@;
}

my ($changes, $events, $diagnostics) = persist_module_results(
    [{ module => $module, status => 'FAIL', error => 'XS unsupported' }],
    1, $module, 'target.log',
);

is(scalar @$events, 1, 'a repeated failure emits one event');
like($events->[0] // '', qr/\Q$module\E\s+\[XS unsupported\]/,
    'the event shows the module and its current classification');
is($saved{$module}{error}, 'XS unsupported', 'the current result is persisted');
is($changes->{new_fail}, 0, 'a repeated failure does not count as a new failure');
is($changes->{regressed}, 0, 'a repeated failure does not count as a regression');
is($diagnostics->[0]{source_log}, 'target.log', 'the current log can still be archived');

done_testing;
