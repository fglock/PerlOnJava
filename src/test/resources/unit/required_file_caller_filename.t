use strict;
use warnings;
no warnings 'once';
use File::Path qw(make_path);
use File::Spec;
use File::Temp qw(tempdir);
use Test::More tests => 4;

my $dir = tempdir(CLEANUP => 1);
make_path(File::Spec->catdir($dir, 'Local'));
my $module = File::Spec->catfile($dir, 'Local', 'CallerProbe.pm');
open my $fh, '>', $module or die "open $module: $!";
print {$fh} <<'PERL' or die "write $module: $!";
package Local::CallerProbe;
our ($CALLER_PACKAGE, $CALLER_FILE, $CALLER_LINE) = caller;
1;
PERL
close $fh or die "close $module: $!";

my $eval_module = File::Spec->catfile($dir, 'Local', 'EvalCallerProbe.pm');
open my $eval_fh, '>', $eval_module or die "open $eval_module: $!";
print {$eval_fh} <<'PERL' or die "write $eval_module: $!";
package Local::EvalCallerProbe;
our ($CALLER_PACKAGE, $CALLER_FILE, $CALLER_LINE) = caller;
1;
PERL
close $eval_fh or die "close $eval_module: $!";

{
    local @INC = ($dir, @INC);
    local $0 = 'program-name-is-not-the-source.pl';
    my $caller_probe = File::Spec->catfile('Local', 'CallerProbe.pm');
    require $caller_probe;
    my $loaded = eval 'require Local::EvalCallerProbe; 1';
    ok($loaded, 'a real eval require still loads its required file');
}
is($Local::CallerProbe::CALLER_PACKAGE, 'main',
    'file-scope caller reports the requiring package');
is(File::Spec->rel2abs($Local::CallerProbe::CALLER_FILE),
    File::Spec->rel2abs(__FILE__),
    'file-scope caller reports the requiring source filename');
like($Local::EvalCallerProbe::CALLER_FILE, qr/^\(eval \d+\)$/,
    'file-scope caller preserves a real eval require filename');
