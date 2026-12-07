use strict;
use warnings;

use Cwd qw(getcwd);
use File::Spec;
use File::Temp qw(tempdir);
use FindBin;
use Test::More;

my $root = File::Spec->rel2abs(
    File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
my $runner = File::Spec->catfile($root, 'dev', 'tools', 'perl_test_runner.pl');
my $unit_test = File::Spec->catfile(
    'src', 'test', 'resources', 'unit', 'utf8_indirect_import_hint.t');
my $temporary = tempdir(CLEANUP => 1);
my $fake_jperl = File::Spec->catfile($temporary, 'fake-jperl');

write_file($fake_jperl, <<'FAKE_JPERL');
#!/usr/bin/env perl
use strict;
use warnings;
exec $^X, @ARGV;
die "cannot execute system Perl: $!\n";
FAKE_JPERL
chmod 0755, $fake_jperl or die "chmod $fake_jperl failed: $!";

my $old_dir = getcwd();
chdir $root or die "cannot chdir to $root: $!";
local $ENV{PERL5LIB} = '';
open my $runner_output, '-|', $^X, $runner,
    '--jperl', $fake_jperl,
    '--strict-exit',
    '--jobs', '1',
    '--timeout', '15',
    $unit_test
    or die "cannot start test runner: $!";
my $output = do { local $/; <$runner_output> } // '';
my $runner_succeeded = close $runner_output;
chdir $old_dir or die "cannot restore cwd to $old_dir: $!";

ok($runner_succeeded,
    'runner launches the unit test with its fixture library available')
    or diag($output);
like($output, qr/Passed:\s+1\b/,
    'fixture import test completes through the runner without Java harness setup')
    or diag($output);

done_testing;

sub write_file {
    my ($path, $contents) = @_;
    open my $fh, '>', $path or die "cannot write $path: $!";
    print {$fh} $contents;
    close $fh or die "cannot close $path: $!";
}
