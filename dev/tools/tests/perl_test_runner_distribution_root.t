use strict;
use warnings;

use File::Path qw(make_path);
use File::Spec;
use File::Temp qw(tempdir);
use FindBin;
use Test::More;
use lib "$FindBin::Bin/../lib";
use PerlTestRunner::Paths qw(module_distribution_root);

my $repository = tempdir(CLEANUP => 1);
for my $root (
    ['Test-Simple'],
    ['Pod', 'Pod-Usage'],
) {
    make_path(File::Spec->catdir($repository, 'perl5_t', @$root, 't', 'lib'));
}
make_path(File::Spec->catdir($repository, 'perl5_t', 'Test-Simple', 'Legacy'));
make_path(File::Spec->catdir($repository, 'perl5_t', 'Pod', 'Pod-Usage', 'pod'));

is(module_distribution_root(
        'perl5_t/Test-Simple/Legacy/diag.t', $repository),
    File::Spec->catdir('perl5_t', 'Test-Simple'),
    'nested Test::Simple tests run from their distribution root');
is(module_distribution_root(
        'perl5_t/Pod/Pod-Usage/pod/pod2usage.t', $repository),
    File::Spec->catdir('perl5_t', 'Pod', 'Pod-Usage'),
    'Pod::Usage fixture tests run from their distribution root');
ok(!defined module_distribution_root('perl5_t/t/op/gv.t', $repository),
    'core tests are not mistaken for imported distributions');

my $makefile = File::Spec->catfile($FindBin::Bin, '..', '..', '..', 'Makefile');
open my $makefile_fh, '<', $makefile or die "cannot read $makefile: $!";
my $make_text = do { local $/; <$makefile_fh> };
close $makefile_fh or die "cannot close $makefile: $!";
like($make_text, qr/^test-modules:.*?^\s*\tperl dev\/tools\/perl_test_runner\.pl --strict-exit\b/ms,
    'test-modules fails when the runner records a failing or timed-out test');

done_testing;
